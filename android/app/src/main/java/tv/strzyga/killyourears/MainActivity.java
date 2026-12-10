package tv.strzyga.killyourears;

import android.app.Activity;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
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
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** Okno aplikacji: ładuje zawsze najnowszą wersję z GitHub Pages, bez internetu wersję wbudowaną. */
public class MainActivity extends Activity {
    private static final String URL = "https://strzygatv.github.io/kill-your-ears-player/#radio";
    private static final String OFFLINE = "file:///android_asset/index.html#pliki";
    private static final int PICK = 41;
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
        s.setUserAgentString(s.getUserAgentString() + " KillYourEarsApp/android");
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
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("audio/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(Intent.createChooser(i, "Wybierz pliki audio"), PICK); }
                catch (Exception e) { pending = null; return false; }
                return true;
            }
        });
        Uri in = getIntent() != null ? getIntent().getData() : null;
        if (in != null) web.loadUrl(in.toString());
        else if (state != null) web.restoreState(state);
        else web.loadUrl(URL);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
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
