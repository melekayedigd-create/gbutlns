package app.loopbox;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * While this is on, every new video that lands in the gallery is kept in Loopbox by itself.
 * The floating button chooses "video" or "song only". It cannot see or touch other apps.
 */
public class SaveButtonService extends Service {
    private static final String CH = "saver";
    static volatile boolean running;
    private static SaveButtonService live;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private Library lib;
    private WindowManager wm;
    private LinearLayout pad;
    private ImageView videoIcon, songIcon;
    private WindowManager.LayoutParams at;
    private boolean shown, copying, songOnly, inLoopbox;
    private int count;
    private long lastId, sizeId, sizeSeen;
    private ContentObserver observer;
    private final Runnable look = new Runnable() { @Override public void run() { lookForVideo(); } };

    static void start(Context c) { c.startForegroundService(new Intent(c, SaveButtonService.class).setAction("start")); }

    static void stop(Context c) { c.stopService(new Intent(c, SaveButtonService.class)); }

    /** The button is only useful outside Loopbox. Called on the main thread. */
    static void loopboxVisible(boolean visible) {
        if (live == null) return;
        live.inLoopbox = visible;
        live.showButton();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        live = this;
        running = true;
        lib = new Library(this);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        NotificationChannel ch = new NotificationChannel(CH, "Save button", NotificationManager.IMPORTANCE_LOW);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        lastId = newestId();
        observer = new ContentObserver(main) {
            @Override public void onChange(boolean self) { again(500); }
        };
        getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer);
        buildButton();
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String a = i == null || i.getAction() == null ? "" : i.getAction();
        notification();
        if (a.equals("video")) mode(false);
        else if (a.equals("song")) mode(true);
        else if (a.equals("stop")) { stopSelf(); return START_NOT_STICKY; }
        showButton();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        if (live == this) live = null;
        main.removeCallbacksAndMessages(null);
        getContentResolver().unregisterContentObserver(observer);
        if (shown) wm.removeView(pad);
        shown = false;
        work.shutdown();
        super.onDestroy();
    }

    // ---- notification ----
    private Notification.Action act(int icon, String label, String a) {
        PendingIntent p = PendingIntent.getService(this, ("save" + a).hashCode(), new Intent(this, SaveButtonService.class).setAction(a),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, p).build();
    }

    private void notification() {
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_save)
                .setContentTitle(songOnly ? "Keeping songs only" : "Keeping new videos")
                .setContentText(count == 0 ? "In TikTok, tap Share, then Save video" : count + " saved so far")
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .addAction(songOnly ? act(R.drawable.ic_save, "Keep videos", "video") : act(R.drawable.ic_note, "Songs only", "song"))
                .addAction(act(R.drawable.ic_close, "Turn off", "stop"))
                .build();
        startForeground(2, n);
    }

    private void mode(boolean song) {
        songOnly = song;
        paint();
        notification();
    }

    private void say(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ---- the floating button ----
    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private DisplayMetrics screen() {
        DisplayMetrics m = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(m);
        return m;
    }

    @SuppressWarnings("deprecation")
    private void buildButton() {
        final SharedPreferences prefs = getSharedPreferences("button", MODE_PRIVATE);
        pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE618161B);
        bg.setCornerRadius(dp(25));
        pad.setBackground(bg);
        pad.setPadding(dp(4), dp(4), dp(4), dp(4));
        videoIcon = icon(R.drawable.ic_save, "Keep videos");
        songIcon = icon(R.drawable.ic_note, "Keep only songs");
        ImageView close = icon(R.drawable.ic_close, "Turn off the save button");
        close.setColorFilter(0xFFAAA3AE);
        videoIcon.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            mode(false);
            say("Now tap Share, then Save video");
        }});
        songIcon.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            mode(true);
            say("Songs only. Tap Share, then Save video");
        }});
        close.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { stopSelf(); } });
        paint();

        at = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        at.gravity = Gravity.TOP | Gravity.LEFT;
        at.x = prefs.getInt("x", dp(8));
        at.y = prefs.getInt("y", screen().heightPixels / 3);

        // Tap = choose, drag = move the button; it sticks to the nearest side
        View.OnTouchListener touch = new View.OnTouchListener() {
            float dx, dy;
            int sx, sy;
            boolean moved;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        dx = e.getRawX(); dy = e.getRawY(); sx = at.x; sy = at.y; moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (Math.hypot(e.getRawX() - dx, e.getRawY() - dy) > dp(10)) moved = true;
                        if (moved) {
                            at.x = sx + Math.round(e.getRawX() - dx);
                            at.y = sy + Math.round(e.getRawY() - dy);
                            if (shown) wm.updateViewLayout(pad, at);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) { v.performClick(); return true; }
                        DisplayMetrics m = screen();
                        at.x = at.x + pad.getWidth() / 2 < m.widthPixels / 2 ? dp(8) : m.widthPixels - pad.getWidth() - dp(8);
                        at.y = Math.max(dp(40), Math.min(at.y, m.heightPixels - pad.getHeight() - dp(60)));
                        if (shown) wm.updateViewLayout(pad, at);
                        prefs.edit().putInt("x", at.x).putInt("y", at.y).apply();
                        return true;
                }
                return false;
            }
        };
        for (int i = 0; i < pad.getChildCount(); i++) pad.getChildAt(i).setOnTouchListener(touch);
    }

    private ImageView icon(int res, String label) {
        ImageView v = new ImageView(this);
        v.setImageResource(res);
        v.setContentDescription(label);
        v.setPadding(dp(10), dp(10), dp(10), dp(10));
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
        pad.addView(v);
        return v;
    }

    /** The orange circle shows what will be kept. */
    private void paint() {
        for (ImageView v : new ImageView[] {videoIcon, songIcon}) {
            boolean on = (v == songIcon) == songOnly;
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(on ? 0xFFFF7A59 : 0);
            v.setBackground(d);
            v.setColorFilter(on ? 0xFF1A0D09 : 0xFFF5F2F4);
        }
    }

    private void showButton() {
        boolean on = !inLoopbox && Settings.canDrawOverlays(this);
        if (on == shown) return;
        try {
            if (on) wm.addView(pad, at); else wm.removeView(pad);
            shown = on;
        } catch (RuntimeException ignored) { }
    }

    // ---- catching new videos ----
    private void again(long ms) {
        main.removeCallbacks(look);
        main.postDelayed(look, ms);
    }

    private long newestId() {
        try (Cursor q = getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.Video.Media._ID}, null, null, MediaStore.Video.Media._ID + " DESC")) {
            return q != null && q.moveToFirst() ? q.getLong(0) : 0;
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    private void lookForVideo() {
        if (copying) return;
        long id = 0, size = 0;
        String path = "";
        try (Cursor q = getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.Video.Media._ID, MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DATA},
                MediaStore.Video.Media._ID + ">?", new String[] {String.valueOf(lastId)}, MediaStore.Video.Media._ID + " ASC")) {
            if (q != null && q.moveToFirst()) {
                id = q.getLong(0);
                size = q.getLong(1);
                path = String.valueOf(q.getString(2));
            }
        } catch (Exception ignored) { }
        if (id == 0) return;
        // Copies that Loopbox itself put in the gallery
        if (path.contains("/Movies/Loopbox/")) { lastId = id; again(100); return; }
        // Wait until the file has stopped growing
        if (id != sizeId || size != sizeSeen || size == 0) { sizeId = id; sizeSeen = size; again(1200); return; }

        lastId = id;
        copying = true;
        final boolean song = songOnly;
        final Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
        work.execute(new Runnable() { @Override public void run() {
            boolean good = false;
            try {
                JSONObject o = lib.importVideo(uri);
                o.put("info", new JSONObject().put("only", song ? "song" : "").put("savedAt", System.currentTimeMillis()));
                lib.addToInbox(o);
                good = true;
            } catch (Exception ignored) { }
            final boolean ok = good;
            main.post(new Runnable() { @Override public void run() {
                copying = false;
                if (ok) {
                    count++;
                    notification();
                    MainActivity.inboxChanged();
                }
                say(!ok ? "Loopbox couldn't copy this video. It is still in your gallery." : song ? "Song saved in Loopbox" : "Saved in Loopbox");
                again(300);
            }});
        }});
    }
}
