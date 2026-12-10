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
    private WebView web;
    private ValueCallback<Uri[]> pending;
    private PermissionRequest camReq;
    private static final int CAM = 42;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Window w = getWindow();
        w.setStatusBarColor(Color.parseColor("#17191D"));
        w.setNavigationBarColor(Color.parseColor("#17191D"));
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#17191D"));
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setAllowFileAccess(true);
        s.setUserAgentString(s.getUserAgentString() + " KillYourEarsApp/android KyeProxy/1");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String h = u.getHost();
                if (h != null && h.endsWith("strzygatv.github.io")) return false;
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
                try {
                    String target = u.getQueryParameter("u");
                    HttpURLConnection c = null;
                    for (int i = 0; i < 6 && target != null; i++) {
                        c = (HttpURLConnection) new java.net.URL(target).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(15000);
                        c.setReadTimeout(30000);
                        c.setRequestProperty("User-Agent", "KillYourEars/1.0");
                        c.setRequestProperty("Icy-MetaData", "0");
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
                    InputStream in = c.getInputStream();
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
                boolean folder = mode != FileChooserParams.MODE_OPEN && mode != FileChooserParams.MODE_OPEN_MULTIPLE;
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
        if (in != null) web.loadUrl(in.toString());
        else if (state != null) web.restoreState(state);
        else web.loadUrl(URL);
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
        if (i != null && i.getData() != null) web.loadUrl(i.getData().toString());
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == CAM && camReq != null) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) camReq.grant(camReq.getResources()); else camReq.deny();
            camReq = null;
        }
    }

    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); web.saveState(b); }

    /* Muzyka gra dalej po zminimalizowaniu: celowo nie wstrzymujemy WebView w onPause. */
    @Override protected void onPause() { super.onPause(); }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else moveTaskToBack(true);
    }

    @Override protected void onDestroy() { if (web != null) web.destroy(); super.onDestroy(); }
}
