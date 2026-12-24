package tv.strzyga.killyourears;

import android.app.Activity;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.DocumentsContract;
import java.util.ArrayList;
import org.json.JSONObject;
import android.webkit.PermissionRequest;
import android.webkit.JavascriptInterface;
import android.provider.MediaStore;
import android.content.ContentUris;
import android.os.Build;
import org.json.JSONArray;
import java.io.FilterInputStream;
import java.io.IOException;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.HashMap;
import java.util.Map;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** Okno aplikacji: ładuje zawsze najnowszą wersję z GitHub Pages, bez internetu wersję wbudowaną. */
public class MainActivity extends Activity {
    private static final String URL = "https://strzygatv.github.io/kill-your-ears-player/#radio";
    private static final String OFFLINE = "file:///android_asset/index.html#pliki";
    private static final int PICK = 41;
    private static final int TREE = 43;
    private static final String AUD = "(?i).*\\.(mp3|flac|ogg|oga|opus|m4a|aac|wav|webm)$";
    WebView web;
    private ValueCallback<Uri[]> pending;
    private PermissionRequest camReq;
    private static final int CAM = 42;
    private static final int LIB = 44;
    private volatile boolean forceFolder = false;
    private boolean askedNotif = false;

    /** Most dla strony: wybór folderu i biblioteka muzyki z telefonu. */
    public class Bridge {
        @JavascriptInterface public void wantFolder() { forceFolder = true; }
        @JavascriptInterface public void library() { runOnUiThread(() -> {
            String perm = Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_AUDIO" : Manifest.permission.READ_EXTERNAL_STORAGE;
            if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) loadLibrary();
            else requestPermissions(new String[]{ perm }, LIB);
        }); }
        @JavascriptInterface public int version() { return 9; }
        @JavascriptInterface public String appVersion() { try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; } }
        @JavascriptInterface public String icy() { return icyTitle; }
        @JavascriptInterface public String icyName() { return icyName; }
        private void svc(java.util.function.Consumer<KyeService> f) { runOnUiThread(() -> {
            if (KyeService.inst != null && KyeService.inst.player != null) { f.accept(KyeService.inst); return; }
            try { startService(new Intent(MainActivity.this, KyeService.class)); } catch (Exception e) { }
            web.postDelayed(() -> { if (KyeService.inst != null && KyeService.inst.player != null) f.accept(KyeService.inst); }, 400);
        }); }
        @JavascriptInterface public void nplay(String json) { svc(k -> k.play(json)); }
        @JavascriptInterface public void nqueue(String json) { svc(k -> k.queue(json)); }
        @JavascriptInterface public void nindex(int i) { svc(k -> { try { k.player.seekTo(i, 0); k.player.prepare(); k.player.play(); } catch (Exception e) { } }); }
        @JavascriptInterface public void nmode(int rep, boolean shuf) { svc(k -> { k.player.setRepeatMode(rep == 2 ? androidx.media3.common.Player.REPEAT_MODE_ONE : rep == 1 ? androidx.media3.common.Player.REPEAT_MODE_ALL : androidx.media3.common.Player.REPEAT_MODE_OFF); k.player.setShuffleModeEnabled(shuf); }); }
        @JavascriptInterface public void npause() { svc(k -> k.player.pause()); }
        @JavascriptInterface public void nresume() { svc(k -> { if (k.player.getPlaybackState() == androidx.media3.common.Player.STATE_IDLE) k.player.prepare(); k.player.play(); }); }
        @JavascriptInterface public void nstop() { svc(k -> k.player.stop()); }
        @JavascriptInterface public void nseek(long ms) { svc(k -> k.player.seekTo(ms)); }
        @JavascriptInterface public void nvol(float v) { svc(k -> k.player.setVolume(Math.max(0f, Math.min(1f, v)))); }
        @JavascriptInterface public void neq(String json) { KyeService.dsp.setParams(json); }
        @JavascriptInterface public String nlevels() { return Dsp.levels(); }
        @JavascriptInterface public void nupdate(String url) { Updater.run(MainActivity.this, url); }
        @JavascriptInterface public void nart(String b64) { svc(k -> k.setArt(b64, null)); }
        @JavascriptInterface public void nartUrl(String url) { svc(k -> k.setArt(null, url)); }
        @JavascriptInterface public void nlib(String json) { KyeService.setLib(MainActivity.this, json); }
        @JavascriptInterface public void nsleep(double ms) { svc(k -> k.sleep(ms)); }
        @JavascriptInterface public void nalarm(String json) { KyeService.alarmSet(MainActivity.this, json); }
        @JavascriptInterface public void nrec(String json) { svc(k -> k.rec(json)); }
        @JavascriptInterface public String nhist() { return KyeService.takeHist(MainActivity.this); }
    }

    private void loadLibrary() {
        new Thread(() -> {
            JSONArray a = new JSONArray();
            boolean rel = Build.VERSION.SDK_INT >= 29;
            String[] cols = { MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.YEAR, MediaStore.Audio.Media.TRACK,
                rel ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA, rel ? MediaStore.Audio.Media.VOLUME_NAME : MediaStore.Audio.Media._ID };
            java.util.Map<String, String> vols = volNames();
            try (Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols, null, null, null)) {
                while (c != null && c.moveToNext()) {
                    String name = c.getString(1);
                    if (name == null) continue;
                    String path = c.getString(9);
                    if (path == null) path = "";
                    if (!rel) { int k = path.lastIndexOf('/'); path = k > 0 ? path.substring(0, k) : ""; path = path.replaceFirst("^/storage/emulated/0/?", "").replaceFirst("^/storage/[^/]+/?", "Pendrive lub karta/"); }
                    path = path.replaceAll("/+$", "");
                    if (rel) { String vn = c.getString(10); if (vn != null && !vn.equals("external_primary") && !vn.equals("external")) { String d = vols.get(vn); path = (d == null ? "Pendrive " + vn : d) + (path.isEmpty() ? "" : "/" + path); } }
                    JSONObject o = new JSONObject();
                    o.put("i", c.getLong(0)); o.put("n", name); o.put("s", c.getLong(2)); o.put("p", path);
                    o.put("t", c.getString(3)); o.put("a", c.getString(4)); o.put("l", c.getString(5));
                    o.put("d", c.getLong(6)); o.put("y", c.getInt(7)); o.put("k", c.getInt(8) % 1000);
                    a.put(o);
                }
            } catch (Exception e) { }
            final String js = "window.__kyeLib&&window.__kyeLib(" + a.toString() + ")";
            runOnUiThread(() -> web.evaluateJavascript(js, null));
        }).start();
    }

    /** Nazwy pamięci USB / kart SD (np. „SanDisk”) dla folderów w eksploratorze muzyki. */
    private java.util.Map<String, String> volNames() {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.os.storage.StorageManager sm = (android.os.storage.StorageManager) getSystemService(STORAGE_SERVICE);
                for (android.os.storage.StorageVolume v : sm.getStorageVolumes()) {
                    String n = v.getMediaStoreVolumeName(); if (n == null || v.isPrimary()) continue;
                    String d = v.getDescription(this); m.put(n, (v.isRemovable() ? "💾 " : "") + (d == null ? n : d).replace('/', ' '));
                }
            }
        } catch (Exception e) { }
        return m;
    }

    static volatile String icyTitle = "", icyName = "";

    /** Wycina z radia metadane ICY (tytuł utworu = „RDS”) i podaje czysty dźwięk. */
    static class Icy extends FilterInputStream {
        final int metaint; int left;
        Icy(java.io.InputStream in, int mi) { super(in); metaint = mi; left = mi; }
        private void meta() throws IOException {
            int n = in.read(); if (n < 0) return; n *= 16; if (n == 0) { left = metaint; return; }
            byte[] b = new byte[n]; int o = 0; while (o < n) { int r = in.read(b, o, n - o); if (r < 0) break; o += r; }
            String m = new String(b, 0, o, "UTF-8");
            int i = m.indexOf("StreamTitle='");
            if (i >= 0) { int j = m.indexOf("';", i + 13); if (j < 0) j = m.lastIndexOf('\''); if (j > i + 13) icyTitle = m.substring(i + 13, j).trim(); else if (j == i + 13) icyTitle = ""; }
            left = metaint;
        }
        @Override public int read() throws IOException { if (left == 0) meta(); int b = in.read(); if (b >= 0) left--; return b; }
        @Override public int read(byte[] b, int o, int l) throws IOException { if (left == 0) meta(); int r = in.read(b, o, Math.min(l, left)); if (r > 0) left -= r; return r; }
    }

    /** Ogranicza strumień do zadanej liczby bajtów (dla przewijania utworów). */
    static class Limit extends FilterInputStream {
        long left;
        Limit(java.io.InputStream in, long n) { super(in); left = n; }
        @Override public int read() throws IOException { if (left <= 0) return -1; int b = super.read(); if (b >= 0) left--; return b; }
        @Override public int read(byte[] b, int o, int l) throws IOException { if (left <= 0) return -1; int r = super.read(b, o, (int) Math.min(l, left)); if (r > 0) left -= r; return r; }
    }

    private WebResourceResponse localTrack(Uri u, WebResourceRequest r, Map<String, String> h) {
        try {
            long id = Long.parseLong(u.getQueryParameter("id"));
            Uri cu = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
            long total;
            try (android.content.res.AssetFileDescriptor fd = getContentResolver().openAssetFileDescriptor(cu, "r")) { total = fd.getLength(); }
            String mime = getContentResolver().getType(cu);
            if (mime == null) mime = "audio/mpeg";
            long a = 0, b = total - 1;
            String qa = u.getQueryParameter("a"), qb = u.getQueryParameter("b");
            boolean partial = false;
            if (qa != null) { a = Long.parseLong(qa); if (qb != null) b = Math.min(total - 1, Long.parseLong(qb) - 1); mime = "application/octet-stream"; }
            else {
                String rg = null;
                for (Map.Entry<String, String> e : r.getRequestHeaders().entrySet()) if ("range".equalsIgnoreCase(e.getKey())) rg = e.getValue();
                if (rg != null && rg.startsWith("bytes=")) {
                    String[] p = rg.substring(6).split("-", 2);
                    if (!p[0].isEmpty()) a = Long.parseLong(p[0].trim());
                    if (p.length > 1 && !p[1].trim().isEmpty()) b = Math.min(total - 1, Long.parseLong(p[1].trim()));
                    partial = true;
                }
            }
            if (a > b) { a = Math.max(0, b); }
            java.io.InputStream in = getContentResolver().openInputStream(cu);
            long sk = a; while (sk > 0) { long n = in.skip(sk); if (n <= 0) break; sk -= n; }
            h.put("Accept-Ranges", "bytes");
            h.put("Content-Length", String.valueOf(b - a + 1));
            if (partial) h.put("Content-Range", "bytes " + a + "-" + b + "/" + total);
            return new WebResourceResponse(mime, null, partial ? 206 : 200, partial ? "Partial Content" : "OK", h, new Limit(in, b - a + 1));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h, null);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Window w = getWindow();
        w.setStatusBarColor(Color.parseColor("#17191D"));
        w.setNavigationBarColor(Color.parseColor("#17191D"));
        web = new WebView(this);
        KyeService.act = this;
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
            && !getSharedPreferences("app", MODE_PRIVATE).getBoolean("askedNotif2", false)) {
            getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("askedNotif2", true).apply();
            requestPermissions(new String[]{ "android.permission.POST_NOTIFICATIONS" }, 45);
        }
        try { startService(new Intent(this, KyeService.class)); } catch (Exception e) { }
        connectCtl();
        web.setBackgroundColor(Color.parseColor("#17191D"));
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setAllowFileAccess(true);
        s.setUserAgentString(s.getUserAgentString() + " KillYourEarsApp/android KyeProxy/1 KyeLib/1 KyeMedia/1 KyeIcy/1 KyeEngine/1 KyeUpd/1" + (isTv() ? " KyeTV/1" : ""));
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String h = u.getHost();
                if ("https".equals(u.getScheme()) && "strzygatv.github.io".equals(h)) return false;
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { }
                return true;
            }
            /** Pośrednik dla strumieni radia: dodaje zgodę CORS, żeby mierniki i korektor dostały dźwięk. */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (!"kye.proxy".equals(u.getHost())) return null;
                Map<String, String> h = new HashMap<>();
                h.put("Access-Control-Allow-Origin", "*");
                h.put("Cache-Control", "no-cache");
                if ("/m".equals(u.getPath())) return localTrack(u, r, h);
                try {
                    String target = u.getQueryParameter("u");
                    HttpURLConnection c = null;
                    for (int i = 0; i < 6 && target != null; i++) {
                        c = (HttpURLConnection) new java.net.URL(target).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(15000);
                        c.setReadTimeout(30000);
                        c.setRequestProperty("User-Agent", "KillYourEars/1.0");
                        c.setRequestProperty("Icy-MetaData", "1");
                        int code = c.getResponseCode();
                        if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                            target = new java.net.URL(new java.net.URL(target), c.getHeaderField("Location")).toString();
                            c.disconnect(); c = null; continue;
                        }
                        break;
                    }
                    if (c == null) return new WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", h, null);
                    int code = c.getResponseCode();
                    if (code >= 400) return new WebResourceResponse("text/plain", "utf-8", code, "Error", h, null);
                    String ct = c.getContentType();
                    if (ct == null || ct.isEmpty() || ct.startsWith("text/html")) ct = "audio/mpeg";
                    if (ct.contains(";")) ct = ct.substring(0, ct.indexOf(';')).trim();
                    InputStream in = new java.io.BufferedInputStream(c.getInputStream(), 65536);
                    icyTitle = ""; String nm = c.getHeaderField("icy-name"); icyName = nm == null ? "" : nm;
                    try { String mi = c.getHeaderField("icy-metaint"); if (mi != null) in = new Icy(in, Integer.parseInt(mi.trim())); } catch (Exception e) { }
                    return new WebResourceResponse(ct, null, 200, "OK", h, in);
                } catch (Exception e) {
                    return new WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", h, null);
                }
            }
            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame() && !r.getUrl().toString().startsWith("file:")) v.loadUrl(OFFLINE);
            }
        });
        web.addJavascriptInterface(new Bridge(), "KyeNative");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest r) {
                runOnUiThread(() -> {
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) r.grant(r.getResources());
                    else { camReq = r; requestPermissions(new String[]{ Manifest.permission.CAMERA }, CAM); }
                });
            }
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (pending != null) pending.onReceiveValue(null);
                pending = cb;
                int mode = p.getMode();
                boolean folder = forceFolder || (mode != FileChooserParams.MODE_OPEN && mode != FileChooserParams.MODE_OPEN_MULTIPLE);
                forceFolder = false;
                try {
                    if (folder) {
                        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), TREE);
                    } else {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("*/*");
                        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{ "audio/*", "application/ogg", "application/x-flac", "application/octet-stream" });
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        startActivityForResult(i, PICK);
                    }
                } catch (Exception e) { pending = null; return false; }
                return true;
            }
        });
        Uri in = getIntent() != null ? getIntent().getData() : null;
        if (in != null && quick(in, true)) { }
        else if (in != null) web.loadUrl(nasz(in) ? in.toString() : URL);
        else if (state != null) web.restoreState(state);
        else web.loadUrl(URL);
    }

    /** Z innych aplikacji otwieramy tylko własną stronę – obca nie dostanie mostka KyeNative. */
    private static boolean nasz(Uri u) {
        String p = u.getPath();
        return "https".equals(u.getScheme()) && "strzygatv.github.io".equals(u.getHost()) && p != null && p.startsWith("/kill-your-ears-player");
    }

    /** Szybkie uruchomienie z nawigacji: killyourears://play (gra i wraca), killyourears://mini (gra + małe okienko). */
    private boolean quick(Uri u, boolean fresh) {
        String mode = null;
        if ("killyourears".equals(u.getScheme())) mode = u.getHost();
        else { String f = u.getFragment(); if ("play".equals(f) || "auto".equals(f) || "mini".equals(f)) mode = f; }
        if (mode == null) return false;
        if (mode.equals("open")) { if (fresh) web.loadUrl(URL); return true; }
        if (mode.equals("station")) {
            // Stacja przekazana z przeglądarki (strona HTTPS nie może grać HTTP): zagraj ją tutaj.
            try {
                String url = u.getQueryParameter("u");
                if (url == null || !url.startsWith("http")) return false;
                String id = u.getQueryParameter("id"); if (id == null || id.isEmpty()) id = "u-" + Math.abs(url.hashCode());
                final JSONObject j = new JSONObject().put("kind", "radio").put("id", "s:" + id).put("uri", url)
                    .put("title", u.getQueryParameter("n") == null ? url : u.getQueryParameter("n"))
                    .put("sub", u.getQueryParameter("t") == null ? "" : u.getQueryParameter("t"))
                    .put("art", u.getQueryParameter("i") == null ? "" : u.getQueryParameter("i"));
                Runnable go = () -> { if (KyeService.inst != null && KyeService.inst.player != null) KyeService.inst.play(j.toString()); };
                if (KyeService.inst != null && KyeService.inst.player != null) go.run();
                else { try { startService(new Intent(this, KyeService.class)); } catch (Exception e) { } web.postDelayed(go, 700); }
                if (fresh) web.loadUrl(URL);
            } catch (Exception e) { return false; }
            return true;
        }
        if (mode.equals("auto")) mode = "play";
        if (fresh) web.loadUrl(URL);
        playLast();
        if (mode.equals("mini") && Build.VERSION.SDK_INT >= 26) {
            web.postDelayed(() -> {
                try {
                    enterPictureInPictureMode(new android.app.PictureInPictureParams.Builder().setAspectRatio(new android.util.Rational(16, 10)).build());
                } catch (Exception e) { moveTaskToBack(true); }
            }, fresh ? 1500 : 300);
        } else web.postDelayed(() -> moveTaskToBack(true), fresh ? 900 : 200);
        return true;
    }

    private void playLast() {
        Runnable go = () -> {
            KyeService k = KyeService.inst;
            if (k == null || k.player == null) return;
            if (k.player.isPlaying()) return;
            k.playLast();
        };
        if (KyeService.inst != null && KyeService.inst.player != null) { go.run(); return; }
        try { startService(new Intent(this, KyeService.class)); } catch (Exception e) { }
        web.postDelayed(go, 500);
    }

    @Override
    public void onPictureInPictureModeChanged(boolean pip, android.content.res.Configuration c) {
        super.onPictureInPictureModeChanged(pip, c);
        if (web != null) web.evaluateJavascript("document.documentElement.classList.toggle('pip'," + pip + ")", null);
    }

    /** Przechodzi folder (z podfolderami) i zbiera pliki audio; ścieżki przekazuje stronie do drzewa folderów. */
    private void scanTree(Uri tree, ArrayList<Uri> out, JSONObject paths, String docId, String rel, int depth) {
        if (depth > 8 || out.size() >= 4000) return;
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = { DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE };
        try (Cursor c = getContentResolver().query(kids, cols, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
                long size = c.isNull(3) ? -1 : c.getLong(3);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) scanTree(tree, out, paths, id, rel + "/" + name, depth + 1);
                else if (name != null && ((mime != null && mime.startsWith("audio/")) || name.matches(AUD))) {
                    out.add(DocumentsContract.buildDocumentUriUsingTree(tree, id));
                    try { paths.put(name + "|" + size, rel + "/" + name); } catch (Exception e) { }
                }
            }
        } catch (Exception e) { }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == TREE && pending != null) {
            final ValueCallback<Uri[]> cb = pending; pending = null;
            if (res != RESULT_OK || data == null || data.getData() == null) { cb.onReceiveValue(null); return; }
            final Uri tree = data.getData();
            try { getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception e) { }
            new Thread(() -> {
                ArrayList<Uri> out = new ArrayList<>(); JSONObject paths = new JSONObject();
                String root = DocumentsContract.getTreeDocumentId(tree);
                String rootName = root.contains(":") ? root.substring(root.lastIndexOf(':') + 1) : root;
                if (rootName.isEmpty()) rootName = "Muzyka";
                if (rootName.contains("/")) rootName = rootName.substring(rootName.lastIndexOf('/') + 1);
                scanTree(tree, out, paths, root, rootName, 0);
                final String js = "window.__kyeDirs=" + paths.toString() + ";";
                runOnUiThread(() -> web.evaluateJavascript(js, v -> cb.onReceiveValue(out.isEmpty() ? null : out.toArray(new Uri[0]))));
            }).start();
            return;
        }
        if (req != PICK || pending == null) { super.onActivityResult(req, res, data); return; }
        Uri[] out = null;
        if (res == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                out = new Uri[n];
                for (int k = 0; k < n; k++) out[k] = data.getClipData().getItemAt(k).getUri();
            } else if (data.getData() != null) out = new Uri[]{ data.getData() };
        }
        pending.onReceiveValue(out);
        pending = null;
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i != null && i.getData() != null && !quick(i.getData(), false) && nasz(i.getData())) web.loadUrl(i.getData().toString());
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == LIB) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) loadLibrary();
            else web.evaluateJavascript("window.__kyeLib&&window.__kyeLib(null)", null);
            return;
        }
        if (req == CAM && camReq != null) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) camReq.grant(camReq.getResources()); else camReq.deny();
            camReq = null;
        }
    }

    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); web.saveState(b); }

    /* Muzyka gra dalej po zminimalizowaniu: celowo nie wstrzymujemy WebView w onPause. */
    @Override protected void onPause() { super.onPause(); }

    /* Oszczędzanie baterii: gdy aplikacja nie jest widoczna (ekran wyłączony, inna apka na wierzchu),
       strona przestaje rysować wskaźniki, a usługa nie wysyła co sekundę stanu. Muzyka gra dalej w KyeService. */
    static volatile boolean fg = false;
    @Override protected void onStart() {
        super.onStart(); fg = true; connectCtl();
        /* Jeśli wcześniej nie było internetu i pokazała się wersja offline, przy powrocie wczytaj aktualną wersję strony. */
        try {
            String u = web != null ? web.getUrl() : null;
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            boolean net = cm != null && cm.getActiveNetwork() != null;
            boolean busy = KyeService.inst != null && KyeService.inst.player != null && KyeService.inst.player.isPlaying() && !KyeService.inst.isRadio();
            if (u != null && u.startsWith("file:") && net && !busy) web.loadUrl(URL);
        } catch (Exception e) { }
        if (web != null) { web.onResume(); web.evaluateJavascript("window.__kyeBg&&window.__kyeBg(false)", null); }
        if (web != null) web.resumeTimers();
        if (KyeService.inst != null) { KyeService.inst.emit(); KyeService.inst.startTick(); }
    }
    @Override protected void onStop() {
        super.onStop(); fg = false;
        if (web != null) {
            web.evaluateJavascript("window.__kyeBg&&window.__kyeBg(true)", null); web.onPause();
            // Gdy muzyka gra w usłudze, strona w tle nie potrzebuje żadnych zegarów (zdarzenia z usługi i tak dochodzą).
            if (!isInPictureInPictureMode()) web.pauseTimers();
        }
    }

    /* Telewizor (Google TV, Android TV, Mi Box): strona włącza wtedy sterowanie pilotem. */
    private boolean isTv() {
        try {
            android.app.UiModeManager um = (android.app.UiModeManager) getSystemService(UI_MODE_SERVICE);
            if (um != null && um.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) return true;
            return getPackageManager().hasSystemFeature("android.software.leanback");
        } catch (Exception e) { return false; }
    }

    @Override
    public void onBackPressed() {
        // Najpierw strona: zamyka okno, wraca folder wyżej albo do poprzedniego ekranu. Dopiero gdy nie ma dokąd, chowa aplikację.
        try {
            web.evaluateJavascript("window.__kyeBack?String(window.__kyeBack()):'x'", v -> {
                if (v != null && v.contains("true")) return;
                if (v != null && v.contains("false")) { moveTaskToBack(true); return; }
                if (web.canGoBack()) web.goBack(); else moveTaskToBack(true);
            });
        } catch (Exception e) { if (web.canGoBack()) web.goBack(); else moveTaskToBack(true); }
    }

    /* Media3 pokazuje powiadomienie (mini player na belce i na ekranie blokady) dopiero,
       gdy do sesji jest podłączony MediaController. Bez tego muzyka grała, ale bez playera. */
    private com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaController> ctlF;
    private void connectCtl() {
        try {
            if (ctlF != null) return;
            androidx.media3.session.SessionToken t = new androidx.media3.session.SessionToken(this, new android.content.ComponentName(this, KyeService.class));
            final com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaController> f = new androidx.media3.session.MediaController.Builder(this, t).buildAsync();
            ctlF = f;
            android.os.Handler mh = new android.os.Handler(android.os.Looper.getMainLooper());
            f.addListener(() -> { try { f.get(); } catch (Exception e) { if (ctlF == f) ctlF = null; mh.postDelayed(this::connectCtl, 1500); } }, mh::post);
        } catch (Exception e) { ctlF = null; }
    }

    @Override protected void onDestroy() { if (ctlF != null) { androidx.media3.session.MediaController.releaseFuture(ctlF); ctlF = null; } KyeService.act = null; try { if (KyeService.inst == null || KyeService.inst.player == null || !KyeService.inst.player.getPlayWhenReady()) stopService(new Intent(this, KyeService.class)); } catch (Exception e) { } if (web != null) web.destroy(); super.onDestroy(); }
}
