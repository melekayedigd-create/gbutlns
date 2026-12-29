package app.loopbox;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ContentUris;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * The floating button on top of TikTok. It uses TikTok's own "Save video",
 * then keeps the file that lands in the gallery.
 */
public class SaveButtonService extends AccessibilityService {
    // Words TikTok uses. If your TikTok is in another language, add its words here (lower case).
    static final String[] SHARE = {"share", "partager", "partage", "مشاركة", "compartir", "teilen", "condividi"};
    static final String[] SAVE = {"save video", "download", "enregistrer la vid", "télécharger", "حفظ الفيديو", "تنزيل",
            "guardar v", "descargar", "video speichern", "salva video"};
    private static final Set<String> TIKTOK = new HashSet<>(Arrays.asList(
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go"));
    private static final Pattern SOUND = Pattern.compile("^(?:sound|son|music|musique|الصوت)\\s*:\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROFILE = Pattern.compile("^(?:(.+?)(?:'s)? profile|profil de (.+))$", Pattern.CASE_INSENSITIVE);
    private static final long GIVE_UP = 90000;

    private static class Job { JSONObject info; long started; boolean byHand; }
    private static class Label { String text; Rect box; AccessibilityNodeInfo node; }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ArrayDeque<Job> jobs = new ArrayDeque<>();
    private Library lib;
    private WindowManager wm;
    private LinearLayout pad;
    private WindowManager.LayoutParams at;
    private boolean shown, busy, watching;
    private long lastId, sizeId, sizeSeen;
    private ContentObserver observer;

    private final Runnable place = new Runnable() { @Override public void run() { showButton(tiktokInFront()); } };
    private final Runnable look = new Runnable() { @Override public void run() { lookForVideo(); } };

    @Override protected void onServiceConnected() {
        lib = new Library(this);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        buildButton();
        observer = new ContentObserver(main) {
            @Override public void onChange(boolean self) {
                if (!jobs.isEmpty()) { main.removeCallbacks(look); main.postDelayed(look, 500); }
            }
        };
        getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer);
        main.post(place);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        main.removeCallbacks(place);
        main.postDelayed(place, 250);
    }

    @Override public void onInterrupt() { }

    @Override public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (observer != null) getContentResolver().unregisterContentObserver(observer);
        showButton(false);
        work.shutdown();
        super.onDestroy();
    }

    // ---- the button ----
    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private DisplayMetrics screen() {
        DisplayMetrics m = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(m);
        return m;
    }

    private void buildButton() {
        final SharedPreferences prefs = getSharedPreferences("button", MODE_PRIVATE);
        pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE618161B);
        bg.setCornerRadius(dp(27));
        pad.setBackground(bg);
        pad.setPadding(dp(4), dp(4), dp(4), dp(4));
        pad.addView(icon(R.drawable.ic_save, "Save this video", true));
        pad.addView(icon(R.drawable.ic_note, "Save only the song", false));

        at = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        at.gravity = Gravity.TOP | Gravity.LEFT;
        at.x = prefs.getInt("x", dp(8));
        at.y = prefs.getInt("y", screen().heightPixels / 3);

        // Tap = save, drag = move the button; it sticks to the nearest side
        final View.OnTouchListener touch = new View.OnTouchListener() {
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

    private ImageView icon(int res, String label, final boolean video) {
        ImageView v = new ImageView(this);
        v.setImageResource(res);
        v.setContentDescription(label);
        v.setPadding(dp(11), dp(11), dp(11), dp(11));
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(46), dp(46)));
        if (video) {
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(0xFFFF7A59);
            v.setBackground(d);
            v.setColorFilter(0xFF1A0D09);
        }
        v.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View x) { save(!video); } });
        return v;
    }

    private void showButton(boolean on) {
        if (on == shown || pad == null) return;
        try {
            if (on) wm.addView(pad, at); else wm.removeView(pad);
            shown = on;
        } catch (RuntimeException ignored) { }
    }

    private void say(final String s) {
        main.post(new Runnable() { @Override public void run() {
            Toast.makeText(SaveButtonService.this, s, Toast.LENGTH_LONG).show();
        }});
    }

    // ---- reading TikTok's screen ----
    private static boolean isTikTok(AccessibilityNodeInfo n) {
        return n != null && n.getPackageName() != null && TIKTOK.contains(n.getPackageName().toString());
    }

    private boolean tiktokInFront() {
        for (AccessibilityWindowInfo w : getWindows())
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && (w.isActive() || w.isFocused()) && isTikTok(w.getRoot()))
                return true;
        // While the button itself is being touched no app window is active: keep it as it is
        for (AccessibilityWindowInfo w : getWindows())
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && (w.isActive() || w.isFocused())) return false;
        return shown;
    }

    private List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> l = new ArrayList<>();
        for (AccessibilityWindowInfo w : getWindows()) {
            AccessibilityNodeInfo r = w.getRoot();
            if (isTikTok(r)) l.add(r);
        }
        return l;
    }

    /** Everything readable that is really on the screen (TikTok also loads the videos above and below). */
    private void labels(AccessibilityNodeInfo n, int depth, List<Label> out, List<AccessibilityNodeInfo> scroll) {
        if (n == null || depth > 70 || !n.isVisibleToUser()) return;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        DisplayMetrics m = screen();
        if (r.centerX() >= 0 && r.centerX() <= m.widthPixels && r.centerY() >= 0 && r.centerY() <= m.heightPixels) {
            for (CharSequence s : new CharSequence[] {n.getText(), n.getContentDescription()}) {
                if (s == null || s.toString().trim().isEmpty()) continue;
                Label l = new Label();
                l.text = s.toString().trim();
                l.box = r;
                l.node = n;
                out.add(l);
            }
            if (n.isScrollable() && r.height() < m.heightPixels * .3 && r.width() > m.widthPixels * .5) scroll.add(n);
        }
        for (int i = 0; i < n.getChildCount(); i++) labels(n.getChild(i), depth + 1, out, scroll);
    }

    private static boolean says(Label l, String[] words) {
        if (l.text.length() > 45) return false;
        String t = l.text.toLowerCase(Locale.ROOT);
        for (String w : words) if (t.startsWith(w)) return true;
        return false;
    }

    /** Best guess of song, creator and caption. Everything can be corrected in the app. */
    private JSONObject describe(List<Label> all, boolean songOnly) {
        DisplayMetrics m = screen();
        String song = "", author = "", title = "";
        int low = 0;
        for (Label l : all) {
            Matcher s = SOUND.matcher(l.text), p = PROFILE.matcher(l.text);
            if (s.matches()) { song = s.group(1); low = Integer.MAX_VALUE; }
            else if (p.matches()) author = p.group(1) != null ? p.group(1) : p.group(2);
            else if (l.text.startsWith("@") && author.isEmpty() && !l.text.contains(" ")) author = l.text.substring(1);
            boolean bottomLeft = l.box.centerY() > m.heightPixels * .55 && l.box.left < m.widthPixels * .4;
            if (!bottomLeft) continue;
            if (l.text.length() < 90 && !l.text.contains("\n") && l.text.contains(" - ") && l.box.centerY() >= low) {
                song = l.text;
                low = l.box.centerY();
            } else if (l.text.length() > title.length() && l.text.length() > 8 && !says(l, SHARE)) {
                title = l.text;
            }
        }
        song = song.replaceAll("^[♪♫♬\\s]+", "").trim();
        int cut = song.lastIndexOf(" - ");
        JSONObject o = new JSONObject();
        try {
            o.put("song", cut > 0 ? song.substring(0, cut).trim() : song);
            o.put("artist", cut > 0 ? song.substring(cut + 3).trim() : "");
            o.put("author", author.startsWith("@") ? author.substring(1) : author);
            o.put("title", title.length() > 200 ? title.substring(0, 200) : title);
            o.put("only", songOnly ? "song" : "");
            o.put("savedAt", System.currentTimeMillis());
        } catch (Exception ignored) { }
        return o;
    }

    private void press(Label l) {
        AccessibilityNodeInfo n = l.node;
        for (int i = 0; n != null && i < 5; i++, n = n.getParent())
            if (n.isClickable() && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        Path p = new Path();
        p.moveTo(Math.max(0, l.box.centerX()), Math.max(0, l.box.centerY()));
        dispatchGesture(new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null);
    }

    // ---- one tap ----
    private void save(boolean songOnly) {
        if (busy) return;
        if (!Library.galleryAllowed(this)) {
            say("Open Loopbox first and allow access to your videos");
            return;
        }
        List<Label> all = new ArrayList<>();
        List<AccessibilityNodeInfo> scroll = new ArrayList<>();
        for (AccessibilityNodeInfo r : roots()) labels(r, 0, all, scroll);

        // A save that was left unfinished must not lend its title to this one
        for (Iterator<Job> it = jobs.iterator(); it.hasNext(); ) if (it.next().byHand) it.remove();
        final Job j = new Job();
        j.info = describe(all, songOnly);
        j.started = System.currentTimeMillis();
        if (jobs.isEmpty()) lastId = newestId();
        jobs.add(j);
        main.removeCallbacks(look);
        main.postDelayed(look, 1500);

        // The menu may already be open
        for (Label l : all) if (says(l, SAVE)) { press(l); say("Saving…"); return; }
        Label share = null;
        for (Label l : all)
            if (says(l, SHARE) && (share == null || l.box.centerX() > share.box.centerX())) share = l;
        if (share == null) { j.byHand = true; say("Tap Share, then Save video. Loopbox will keep it."); return; }
        setBusy(true);
        press(share);
        findSave(j, 0);
    }

    private void setBusy(boolean b) {
        busy = b;
        pad.setAlpha(b ? .5f : 1f);
    }

    private void findSave(final Job j, final int tries) {
        main.postDelayed(new Runnable() { @Override public void run() {
            List<Label> all = new ArrayList<>();
            List<AccessibilityNodeInfo> scroll = new ArrayList<>();
            for (AccessibilityNodeInfo r : roots()) labels(r, 0, all, scroll);
            for (Label l : all) if (says(l, SAVE)) {
                press(l);
                setBusy(false);
                say("Saving…");
                return;
            }
            if (tries >= 10) {
                j.byHand = true;
                setBusy(false);
                say("Save video isn't in the menu. The creator may have turned it off. If you see it, tap it and Loopbox will keep the video.");
                return;
            }
            // The row of actions scrolls sideways: move along it
            if (tries % 2 == 1) for (AccessibilityNodeInfo n : scroll) n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            findSave(j, tries + 1);
        }}, tries == 0 ? 700 : 400);
    }

    // ---- catching the file TikTok puts in the gallery ----
    private long newestId() {
        try (Cursor q = getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.Video.Media._ID}, null, null, MediaStore.Video.Media._ID + " DESC")) {
            return q != null && q.moveToFirst() ? q.getLong(0) : 0;
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    private void lookForVideo() {
        main.removeCallbacks(look);
        boolean late = false;
        while (!jobs.isEmpty() && System.currentTimeMillis() - jobs.peek().started > GIVE_UP) { jobs.poll(); late = true; }
        if (late) say("No new video arrived from TikTok, so nothing was saved");
        if (jobs.isEmpty() || watching) return;
        main.postDelayed(look, 1500);

        long id = 0, size = 0;
        try (Cursor q = getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.Video.Media._ID, MediaStore.Video.Media.SIZE}, MediaStore.Video.Media._ID + ">?",
                new String[] {String.valueOf(lastId)}, MediaStore.Video.Media._ID + " ASC")) {
            if (q != null && q.moveToFirst()) { id = q.getLong(0); size = q.getLong(1); }
        } catch (Exception ignored) { }
        if (id == 0) return;
        // Wait until the file has stopped growing
        if (id != sizeId || size != sizeSeen || size == 0) { sizeId = id; sizeSeen = size; return; }

        lastId = id;
        watching = true;
        final Job j = jobs.poll();
        final Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
        work.execute(new Runnable() { @Override public void run() {
            try {
                JSONObject o = lib.importVideo(uri);
                o.put("info", j.info);
                lib.addToInbox(o);
                String song = j.info.optString("song");
                say("song".equals(j.info.optString("only")) ? "Song saved in Loopbox" + (song.isEmpty() ? "" : ": " + song) : "Saved in Loopbox");
                MainActivity.inboxChanged();
            } catch (Exception e) {
                say("Loopbox couldn't copy this video. It is still in your gallery.");
            }
            main.post(new Runnable() { @Override public void run() { watching = false; lookForVideo(); } });
        }});
    }
}
