package app.loopbox;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int PICK = 1, PERM_GALLERY = 2, PERM_NOTIFY = 3;
    private static final Pattern LINK = Pattern.compile("https://[^\\s\"<>]+");

    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final List<JSONObject> waiting = new ArrayList<>();
    private static MainActivity live;
    private WebView web;
    private Library lib;
    private boolean pageReady;
    private String pickFor = "";

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        live = this;
        lib = new Library(this);
        web = new WebView(this);
        web.setBackgroundColor(0xFF0E0D10);
        web.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(true); // the page and the videos are both local files
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
            @SuppressWarnings("deprecation")
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) { return true; }
        });
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        if (b == null) receive(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        receive(i);
    }

    @Override protected void onResume() {
        super.onResume();
        SaveButtonService.loopboxVisible(true);
        send(event("resume"));
    }

    @Override protected void onStop() {
        super.onStop();
        SaveButtonService.loopboxVisible(false);
    }

    @Override protected void onDestroy() {
        if (live == this) live = null;
        work.shutdown();
        net.shutdown();
        web.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        web.evaluateJavascript("window.LB?LB.back():false", new ValueCallback<String>() {
            @Override public void onReceiveValue(String v) { if (!"true".equals(v)) moveTaskToBack(true); }
        });
    }

    // ---- things shared from TikTok, the gallery, … ----
    @SuppressWarnings("deprecation")
    private void receive(Intent i) {
        if (i == null || (i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
        String a = i.getAction();
        if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            ArrayList<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) for (Uri u : l) importVideo(u, "");
        } else if (Intent.ACTION_SEND.equals(a)) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            String text = i.getStringExtra(Intent.EXTRA_TEXT);
            if (u != null) {
                importVideo(u, "");
            } else if (text != null) {
                Matcher m = LINK.matcher(text);
                if (m.find()) send(put(event("link"), "url", m.group()));
                else send(put(event("error"), "message", "There is no link in what you shared"));
            }
        }
    }

    private void importVideo(final Uri u, final String target) {
        send(event("importing"));
        work.execute(new Runnable() { @Override public void run() {
            try {
                JSONObject o = lib.importVideo(u);
                send(put(put(o, "type", "imported"), "target", target));
            } catch (Exception e) {
                String m = e.getMessage();
                boolean full = getFilesDir().getUsableSpace() < 50L << 20;
                send(put(event("error"), "message", full ? "Not enough space on this device" : m == null || m.length() > 60 ? "This video couldn't be saved" : m));
            }
        }});
    }

    @Override protected void onActivityResult(int code, int res, Intent d) {
        super.onActivityResult(code, res, d);
        if (code != PICK || res != RESULT_OK || d == null) return;
        ClipData c = d.getClipData();
        if (c != null) for (int i = 0; i < c.getItemCount(); i++) importVideo(c.getItemAt(i).getUri(), pickFor);
        else if (d.getData() != null) importVideo(d.getData(), pickFor);
    }

    /** The floating button saved something while this screen exists. */
    static void inboxChanged() {
        MainActivity a = live;
        if (a != null) a.send(event("inbox"));
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (code == PERM_GALLERY)
            send(put(event("gallery"), "allowed", r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED));
    }

    // ---- talking to the page ----
    private static JSONObject put(JSONObject o, String k, Object v) {
        try { return o.put(k, v); } catch (JSONException e) { return o; }
    }

    private static JSONObject event(String type) { return put(new JSONObject(), "type", type); }

    private void send(final JSONObject o) {
        runOnUiThread(new Runnable() { @Override public void run() {
            if (isDestroyed()) return;
            if (pageReady) web.evaluateJavascript("LB.on(" + o + ")", null);
            else waiting.add(o);
        }});
    }

    class Bridge {
        @JavascriptInterface public void ready() {
            runOnUiThread(new Runnable() { @Override public void run() {
                pageReady = true;
                for (JSONObject o : waiting) send(o);
                waiting.clear();
            }});
        }
        @JavascriptInterface public String base() { return Uri.fromFile(getFilesDir()).toString() + "/"; }
        @JavascriptInterface public String load() { return lib.load(); }
        @JavascriptInterface public boolean save(String json) { return lib.save(json); }

        @JavascriptInterface public void pick(final String target) {
            runOnUiThread(new Runnable() { @Override public void run() {
                pickFor = target;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("video/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, target.isEmpty());
                try { startActivityForResult(i, PICK); }
                catch (Exception e) { send(put(event("error"), "message", "No file picker on this device")); }
            }});
        }

        @JavascriptInterface public void importUri(String uri, String target) { importVideo(Uri.parse(uri), target); }

        @JavascriptInterface public boolean galleryAllowed() {
            return Library.galleryAllowed(MainActivity.this);
        }
        @JavascriptInterface public void askGallery() {
            // Notifications too: without them Android hides the "Saved in Loopbox" message
            requestPermissions(Build.VERSION.SDK_INT >= 33
                    ? new String[] {Library.galleryPermission(), "android.permission.POST_NOTIFICATIONS"}
                    : new String[] {Library.galleryPermission()}, PERM_GALLERY);
        }

        @JavascriptInterface public void recent(final double since) {
            work.execute(new Runnable() { @Override public void run() {
                send(put(event("recent"), "videos", lib.recent((long) since)));
            }});
        }

        @JavascriptInterface public void info(final String id, final String url) {
            net.execute(new Runnable() { @Override public void run() {
                JSONObject o;
                try { o = LinkInfo.read(url, lib.thumbs); }
                catch (Exception e) { o = put(event("info"), "failed", true); }
                send(put(put(o, "type", "info"), "id", id));
            }});
        }

        @JavascriptInterface public String inbox() { return lib.inbox(); }
        @JavascriptInterface public void dropFromInbox(int n) { lib.dropFromInbox(n); }

        @JavascriptInterface public boolean buttonOn() { return SaveButtonService.running; }
        @JavascriptInterface public boolean overlayAllowed() { return Settings.canDrawOverlays(MainActivity.this); }
        @JavascriptInterface public void askOverlay() {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", getPackageName(), null))); }
            catch (Exception e) { appInfo(); }
        }
        @JavascriptInterface public void appInfo() {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
        }
        @JavascriptInterface public void stopButton() { SaveButtonService.stop(getApplicationContext()); }

        /** Turns the save button on and opens TikTok. */
        @JavascriptInterface public void openTikTok() {
            if (Library.galleryAllowed(MainActivity.this)) SaveButtonService.start(getApplicationContext());
            for (String p : new String[] {"com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go"}) {
                Intent i = getPackageManager().getLaunchIntentForPackage(p);
                if (i != null) { startActivity(i); return; }
            }
            send(put(event("error"), "message", "TikTok isn't installed here"));
        }

        @JavascriptInterface public void remove(String file, String thumb) { lib.remove(file, thumb); }

        @JavascriptInterface public void export(final String file, final String title) {
            work.execute(new Runnable() { @Override public void run() {
                try {
                    lib.export(file, title);
                    send(put(event("done"), "message", "Copied to your gallery"));
                } catch (Exception e) {
                    send(put(event("error"), "message", "The copy didn't work"));
                }
            }});
        }

        @JavascriptInterface public void openLink(String url) {
            if (!url.startsWith("https://")) return;
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
            catch (Exception e) { send(put(event("error"), "message", "No app can open this link")); }
        }

        @JavascriptInterface public void play(String queue, int index) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, PERM_NOTIFY);
            SongService.play(getApplicationContext(), queue, index);
        }
        @JavascriptInterface public void audio(String command, int value) { SongService.command(command, value); }
        @JavascriptInterface public String audioState() { return SongService.state(); }
    }
}
