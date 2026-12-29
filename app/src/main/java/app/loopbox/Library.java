package app.loopbox;

import android.content.ContentResolver;
import android.Manifest;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Everything on disk: videos, thumbnails and the library file (inside the app's private storage). */
class Library {
    final Context c;
    final File root, videos, thumbs, db, bak;

    Library(Context c) {
        this.c = c.getApplicationContext();
        root = this.c.getFilesDir();
        videos = new File(root, "videos");
        thumbs = new File(root, "thumbs");
        db = new File(root, "library.json");
        bak = new File(root, "library.bak.json");
        videos.mkdirs();
        thumbs.mkdirs();
    }

    synchronized String load() {
        for (File f : new File[] {db, bak}) {
            try (InputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                copy(in, o);
                String s = o.toString("UTF-8");
                new JSONObject(s);
                return s;
            } catch (Exception ignored) { }
        }
        return "";
    }

    /** Writes to a new file first, so a crash can never leave a half-written library. */
    synchronized boolean save(String json) {
        File tmp = new File(root, "library.tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(json.getBytes("UTF-8"));
            o.getFD().sync();
        } catch (IOException e) {
            return false;
        }
        if (db.exists()) db.renameTo(bak);
        return tmp.renameTo(db);
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
    }

    File video(String name) { return new File(videos, new File(name).getName()); }

    JSONObject importVideo(Uri uri) throws Exception {
        // Only accept files another app hands over, never paths into this app's own storage
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) throw new IOException("This file can't be opened");
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        File f = new File(videos, id + ".mp4");
        try {
            try (InputStream in = c.getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(f)) {
                if (in == null) throw new IOException("This file can't be opened");
                copy(in, out);
            }
            JSONObject o = new JSONObject();
            MediaMetadataRetriever m = new MediaMetadataRetriever();
            try {
                m.setDataSource(f.getPath());
                if (m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == null)
                    throw new IOException("This file is not a video");
                o.put("dur", num(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)) / 1000.0);
                o.put("sound", m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null);
                o.put("thumb", writeThumb(m.getFrameAtTime(500000), new File(thumbs, id + ".jpg")));
            } finally {
                m.release();
            }
            o.put("file", f.getName());
            o.put("size", f.length());
            o.put("name", displayName(uri));
            o.put("src", uri.toString());
            return o;
        } catch (Exception e) {
            f.delete();
            throw e;
        }
    }

    private static long num(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return 0; }
    }

    private String displayName(Uri uri) {
        try (Cursor q = c.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst() && q.getString(0) != null) return q.getString(0);
        } catch (Exception ignored) { }
        return "";
    }

    static String writeThumb(Bitmap b, File f) {
        if (b == null) return "";
        int w = 480, h = Math.max(1, b.getHeight() * w / b.getWidth());
        try (OutputStream o = new FileOutputStream(f)) {
            Bitmap.createScaledBitmap(b, w, h, true).compress(Bitmap.CompressFormat.JPEG, 82, o);
            return f.getName();
        } catch (IOException e) {
            return "";
        }
    }

    /** Videos that appeared in the gallery since a given moment (seconds), newest first. */
    JSONArray recent(long since) {
        JSONArray out = new JSONArray();
        String[] cols = {MediaStore.Video.Media._ID, MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.DURATION};
        try (Cursor q = c.getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cols,
                MediaStore.Video.Media.DATE_ADDED + ">=?", new String[] {String.valueOf(since)},
                MediaStore.Video.Media.DATE_ADDED + " DESC")) {
            while (q != null && q.moveToNext() && out.length() < 6) {
                long id = q.getLong(0);
                Uri u = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                File t = new File(thumbs, "g" + id + ".jpg");
                if (!t.exists()) {
                    MediaMetadataRetriever m = new MediaMetadataRetriever();
                    try {
                        m.setDataSource(c, u);
                        writeThumb(m.getFrameAtTime(500000), t);
                    } catch (Exception ignored) {
                    } finally {
                        try { m.release(); } catch (Exception ignored) { }
                    }
                }
                out.put(new JSONObject().put("uri", u.toString()).put("added", q.getLong(1))
                        .put("dur", q.getLong(2) / 1000.0).put("thumb", t.exists() ? t.getName() : ""));
            }
        } catch (Exception ignored) { }
        return out;
    }

    static String galleryPermission() {
        return Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_VIDEO" : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    static boolean galleryAllowed(Context c) {
        return c.checkSelfPermission(galleryPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    // Videos saved with the floating button wait here until the app is opened
    String inbox() {
        synchronized (Library.class) {
            try (InputStream in = new FileInputStream(new File(root, "inbox.json"))) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                copy(in, o);
                return new JSONArray(o.toString("UTF-8")).toString();
            } catch (Exception e) {
                return "[]";
            }
        }
    }

    private void writeInbox(JSONArray a) throws IOException {
        File tmp = new File(root, "inbox.tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(a.toString().getBytes("UTF-8"));
            o.getFD().sync();
        }
        if (!tmp.renameTo(new File(root, "inbox.json"))) throw new IOException("inbox");
    }

    void addToInbox(JSONObject o) throws Exception {
        synchronized (Library.class) { writeInbox(new JSONArray(inbox()).put(o)); }
    }

    void dropFromInbox(int n) {
        synchronized (Library.class) {
            try {
                JSONArray old = new JSONArray(inbox()), rest = new JSONArray();
                for (int i = n; i < old.length(); i++) rest.put(old.get(i));
                writeInbox(rest);
            } catch (Exception ignored) { }
        }
    }

    void remove(String file, String thumb) {
        if (file != null && !file.isEmpty()) video(file).delete();
        if (thumb != null && !thumb.isEmpty()) new File(thumbs, new File(thumb).getName()).delete();
    }

    /** Puts a copy back in the phone's gallery (Movies/Loopbox). Android 10 and newer. */
    void export(String file, String title) throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("This needs Android 10 or newer");
        ContentValues v = new ContentValues();
        String clean = title.replaceAll("[^\\p{L}\\p{N} _-]", "").trim();
        if (clean.length() > 60) clean = clean.substring(0, 60).trim();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, (clean.isEmpty() ? "Loopbox" : clean) + ".mp4");
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put("relative_path", "Movies/Loopbox");
        ContentResolver r = c.getContentResolver();
        Uri u = r.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new IOException("The gallery refused the copy");
        try (InputStream in = new FileInputStream(video(file)); OutputStream o = r.openOutputStream(u)) {
            copy(in, o);
        } catch (Exception e) {
            r.delete(u, null, null);
            throw e;
        }
    }
}
