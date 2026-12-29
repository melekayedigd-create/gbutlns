package app.loopbox;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.Html;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Reads the title, creator and song of a shared link through the official oEmbed services. */
class LinkInfo {
    private static final Pattern MUSIC = Pattern.compile("/music/(.+)-(\\d+)$");
    private static final Pattern SOUND = Pattern.compile("title=\"\u266c\\s*([^\"]+)\"");

    static boolean host(String url, String name) {
        try {
            URL u = new URL(url);
            String h = u.getHost().toLowerCase();
            return "https".equals(u.getProtocol()) && (h.equals(name) || h.endsWith("." + name));
        } catch (Exception e) {
            return false;
        }
    }

    static JSONObject read(String link, File thumbs) throws Exception {
        JSONObject o = new JSONObject();
        boolean tt = host(link, "tiktok.com");
        boolean yt = host(link, "youtube.com") || host(link, "youtu.be");
        String url = link;
        if (tt) url = resolve(link);
        o.put("url", url).put("kind", "video");
        if (!tt && !yt) return o;

        Matcher m = MUSIC.matcher(url);
        if (tt && m.find()) {
            String name = URLDecoder.decode(m.group(1), "UTF-8").replace('-', ' ').trim();
            return o.put("kind", "music").put("song", name);
        }
        String api = (tt ? "https://www.tiktok.com/oembed?url=" : "https://www.youtube.com/oembed?format=json&url=");
        JSONObject r = new JSONObject(new String(get(api + URLEncoder.encode(url, "UTF-8")), "UTF-8"));
        o.put("title", r.optString("title")).put("author", r.optString("author_name"));
        Matcher s = SOUND.matcher(r.optString("html"));
        if (s.find()) {
            String full = Html.fromHtml(s.group(1)).toString().trim();
            int i = full.lastIndexOf(" - ");
            o.put("song", i > 0 ? full.substring(0, i) : full).put("artist", i > 0 ? full.substring(i + 3) : "");
        }
        try {
            String t = r.optString("thumbnail_url");
            if (t.startsWith("https://")) {
                byte[] b = get(t);
                Bitmap bmp = BitmapFactory.decodeByteArray(b, 0, b.length);
                o.put("thumb", Library.writeThumb(bmp, new File(thumbs, "l" + UUID.randomUUID() + ".jpg")));
            }
        } catch (Exception ignored) { }
        return o;
    }

    /** Short links (vm.tiktok.com/…) only point to the real address, so follow them step by step. */
    private static String resolve(String link) throws IOException {
        String url = link;
        for (int i = 0; i < 6; i++) {
            String clean = url.split("[?#]")[0].replaceAll("/+$", "");
            if (clean.matches(".*/(video|photo)/\\d+") || MUSIC.matcher(clean).find()) return clean;
            HttpURLConnection h = open(url);
            h.setInstanceFollowRedirects(false);
            try {
                String next = h.getResponseCode() / 100 == 3 ? h.getHeaderField("Location") : null;
                if (next == null) return clean;
                next = new URL(new URL(url), next).toString();
                if (!host(next, "tiktok.com")) return clean;
                url = next;
            } finally {
                h.disconnect();
            }
        }
        return url.split("[?#]")[0];
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(15000);
        return h;
    }

    private static byte[] get(String url) throws IOException {
        HttpURLConnection h = open(url);
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            Library.copy(in, o);
            return o.toByteArray();
        } finally {
            h.disconnect();
        }
    }
}
