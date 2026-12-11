package tv.strzyga.killyourears;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.os.Build;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Samodzielna aktualizacja: pobiera nowy APK z GitHuba i podmienia aplikację. */
class Updater {
    private static final String ACT = "tv.strzyga.killyourears.UPDATE_STATUS";
    private static boolean busy = false;

    static void run(MainActivity a, String url) {
        if (busy) return;
        if (!url.startsWith("https://github.com/strzygaTV/kill-your-ears-player/releases/")) return;
        busy = true;
        new Thread(() -> {
            try {
                HttpURLConnection c = null; String u = url;
                for (int i = 0; i < 8; i++) {
                    c = (HttpURLConnection) new URL(u).openConnection();
                    c.setInstanceFollowRedirects(false); c.setConnectTimeout(20000); c.setReadTimeout(60000);
                    int code = c.getResponseCode();
                    if (code >= 300 && code < 400) { u = new URL(new URL(u), c.getHeaderField("Location")).toString(); c.disconnect(); continue; }
                    break;
                }
                long total = c.getContentLengthLong();
                PackageInstaller pi = a.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                p.setAppPackageName(a.getPackageName());
                if (Build.VERSION.SDK_INT >= 31) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                int sid = pi.createSession(p);
                PackageInstaller.Session s = pi.openSession(sid);
                try (InputStream in = c.getInputStream(); OutputStream out = s.openWrite("app.apk", 0, total > 0 ? total : -1)) {
                    byte[] b = new byte[65536]; long done = 0; int n, last = -1;
                    while ((n = in.read(b)) > 0) {
                        out.write(b, 0, n); done += n;
                        int pr = total > 0 ? (int) (done * 100 / total) : -1;
                        if (pr != last && pr % 5 == 0) { last = pr; js(a, "{\"st\":\"download\",\"p\":" + pr + "}"); }
                    }
                    s.fsync(out);
                }
                a.runOnUiThread(() -> {
                    BroadcastReceiver r = new BroadcastReceiver() {
                        @Override public void onReceive(Context ctx, Intent i) {
                            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
                            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                                if (confirm != null) { confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); try { a.startActivity(confirm); } catch (Exception e) { } }
                                js(a, "{\"st\":\"confirm\"}");
                            } else {
                                busy = false;
                                try { a.unregisterReceiver(this); } catch (Exception e) { }
                                js(a, "{\"st\":\"" + (st == PackageInstaller.STATUS_SUCCESS ? "ok" : "fail") + "\",\"code\":" + st + ",\"msg\":" + org.json.JSONObject.quote(String.valueOf(i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))) + "}");
                            }
                        }
                    };
                    IntentFilter f = new IntentFilter(ACT);
                    if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED); else a.registerReceiver(r, f);
                    int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    PendingIntent cb = PendingIntent.getBroadcast(a, sid, new Intent(ACT).setPackage(a.getPackageName()), fl);
                    s.commit(cb.getIntentSender());
                    s.close();
                    js(a, "{\"st\":\"installing\"}");
                });
            } catch (Exception e) {
                busy = false;
                js(a, "{\"st\":\"fail\",\"msg\":" + org.json.JSONObject.quote(String.valueOf(e.getMessage())) + "}");
            }
        }).start();
    }

    static void js(MainActivity m, String json) {
        m.runOnUiThread(() -> { if (m.web != null) m.web.evaluateJavascript("window.__kyeUpd&&window.__kyeUpd(" + json + ")", null); });
    }
}
