package app.loopbox;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Plays only the sound of saved videos, also with the screen off. */
public class SongService extends Service implements AudioManager.OnAudioFocusChangeListener {
    static class Track { String id, title, artist, file, thumb; }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String CH = "player";
    private static List<Track> queue = new ArrayList<>();
    private static int index;
    private static SongService live;

    private MediaPlayer mp;
    private MediaSession session;
    private boolean ready, noisyOn, resumeOnFocus;
    private int failures;
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { pause(); }
    };

    // ---- called from the page ----
    static void play(final Context c, String json, final int at) {
        final List<Track> q = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Track t = new Track();
                t.id = o.getString("id");
                t.title = o.optString("title");
                t.artist = o.optString("artist");
                t.file = o.getString("file");
                t.thumb = o.optString("thumb");
                q.add(t);
            }
        } catch (JSONException e) { return; }
        if (q.isEmpty()) return;
        MAIN.post(new Runnable() { @Override public void run() {
            queue = q;
            index = Math.max(0, Math.min(at, q.size() - 1));
            c.startForegroundService(new Intent(c, SongService.class).setAction("play"));
        }});
    }

    static void command(final String a, final int value) {
        MAIN.post(new Runnable() { @Override public void run() { if (live != null) live.handle(a, value); } });
    }

    static synchronized String state() {
        SongService s = live;
        JSONObject o = new JSONObject();
        try {
            if (s == null || s.mp == null || queue.isEmpty()) return o.put("on", false).toString();
            o.put("on", true).put("id", queue.get(index).id);
            boolean r = s.ready;
            o.put("playing", r && s.mp.isPlaying());
            o.put("pos", r ? s.mp.getCurrentPosition() / 1000.0 : 0);
            o.put("dur", r ? s.mp.getDuration() / 1000.0 : 0);
        } catch (Exception ignored) { }
        return o.toString();
    }

    // ---- service ----
    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        live = this;
        NotificationChannel ch = new NotificationChannel(CH, "Song player", NotificationManager.IMPORTANCE_LOW);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        session = new MediaSession(this, "Loopbox");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resume(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { step(1); }
            @Override public void onSkipToPrevious() { step(-1); }
            @Override public void onSeekTo(long p) { seek((int) p); }
            @Override public void onStop() { finish(); }
        });
        session.setActive(true);
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String a = i == null ? null : i.getAction();
        if (queue.isEmpty() || a == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        handle(a, 0);
        return START_NOT_STICKY;
    }

    private void handle(String a, int value) {
        switch (a) {
            case "play": failures = 0; open(); break;
            case "toggle": if (ready && mp.isPlaying()) pause(); else resume(); break;
            case "pause": pause(); break;
            case "next": step(1); break;
            case "prev": step(-1); break;
            case "seek": seek(value); break;
            case "stop": finish(); break;
        }
    }

    private AudioManager audio() { return (AudioManager) getSystemService(AUDIO_SERVICE); }

    @SuppressWarnings("deprecation")
    private boolean focus() {
        return audio().requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
                == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    @SuppressWarnings("deprecation")
    private void open() {
        release();
        Track t = queue.get(index);
        final MediaPlayer p = new MediaPlayer();
        mp = p;
        show();
        p.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        p.setAudioStreamType(AudioManager.STREAM_MUSIC);
        p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer x) {
                if (x != mp) return;
                ready = true;
                failures = 0;
                resume();
            }
        });
        p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer x) { if (x == mp && ready) step(1); }
        });
        p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer x, int w, int e) { if (x == mp) failed(); return true; }
        });
        try {
            p.setDataSource(new File(new File(getFilesDir(), "videos"), new File(t.file).getName()).getPath());
            p.prepareAsync();
        } catch (Exception e) {
            failed();
        }
    }

    private void failed() {
        if (++failures >= queue.size()) finish(); else step(1);
    }

    private void step(int d) {
        if (d < 0 && ready && mp.getCurrentPosition() > 3000) { seek(0); return; }
        index = (index + d + queue.size()) % queue.size();
        open();
    }

    private void resume() {
        if (!ready || !focus()) return;
        mp.start();
        if (!noisyOn) registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        noisyOn = true;
        show();
    }

    private void pause() {
        resumeOnFocus = false;
        if (ready && mp.isPlaying()) mp.pause();
        show();
    }

    private void seek(int ms) {
        if (ready) mp.seekTo(ms);
        show();
    }

    private void release() {
        ready = false;
        MediaPlayer p = mp;
        mp = null;
        if (p != null) p.release();
    }

    private void finish() {
        release();
        stopForeground(true);
        stopSelf();
    }

    @Override public void onAudioFocusChange(int f) {
        if (f == AudioManager.AUDIOFOCUS_GAIN) {
            if (resumeOnFocus) resume();
            resumeOnFocus = false;
        } else if (f == AudioManager.AUDIOFOCUS_LOSS) {
            pause();
        } else if (f == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT && ready && mp.isPlaying()) {
            pause();
            resumeOnFocus = true;
        }
    }

    @Override public void onTaskRemoved(Intent i) {
        if (!ready || !mp.isPlaying()) finish();
    }

    @SuppressWarnings("deprecation")
    @Override public void onDestroy() {
        release();
        audio().abandonAudioFocus(this);
        if (noisyOn) unregisterReceiver(noisy);
        session.release();
        if (live == this) live = null;
        super.onDestroy();
    }

    private Notification.Action act(int icon, String label, String a) {
        PendingIntent p = PendingIntent.getService(this, a.hashCode(), new Intent(this, SongService.class).setAction(a),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, p).build();
    }

    /** Notification + lock screen controls. */
    private void show() {
        Track t = queue.get(index);
        boolean on = ready && mp.isPlaying();
        Bitmap art = t.thumb.isEmpty() ? null
                : BitmapFactory.decodeFile(new File(new File(getFilesDir(), "thumbs"), new File(t.thumb).getName()).getPath());
        MediaMetadata.Builder m = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, ready ? mp.getDuration() : 0);
        if (art != null) m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        session.setMetadata(m.build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP)
                .setState(on ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        ready ? mp.getCurrentPosition() : 0, 1f)
                .build());
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle(t.title)
                .setContentText(t.artist)
                .setLargeIcon(art)
                .setOngoing(on)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(PendingIntent.getActivity(this, 1, new Intent(this, MainActivity.class),
                        PendingIntent.FLAG_IMMUTABLE))
                .addAction(act(R.drawable.ic_prev, "Previous", "prev"))
                .addAction(act(on ? R.drawable.ic_pause : R.drawable.ic_play, on ? "Pause" : "Play", "toggle"))
                .addAction(act(R.drawable.ic_next, "Next", "next"))
                .addAction(act(R.drawable.ic_close, "Close", "stop"))
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();
        startForeground(1, n);
    }
}
