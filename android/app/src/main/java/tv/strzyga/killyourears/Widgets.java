package tv.strzyga.killyourears;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Build;
import android.widget.RemoteViews;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONArray;
import org.json.JSONObject;

/** Widgety na ekran główny: mały, odtwarzacz, przezroczysty i duży z ulubionymi stacjami. */
public class Widgets {
    static final String A_TOGGLE = "kye.w.TOGGLE", A_NEXT = "kye.w.NEXT", A_PREV = "kye.w.PREV", A_FAV = "kye.w.FAV";

    public static class Mini extends Base { int layout() { return R.layout.w_mini; } }
    public static class PlayerW extends Base { int layout() { return R.layout.w_player; } }
    public static class Glass extends Base { int layout() { return R.layout.w_glass; } }
    public static class Big extends Base { int layout() { return R.layout.w_big; } }

    public abstract static class Base extends AppWidgetProvider {
        abstract int layout();
        @Override public void onUpdate(Context c, AppWidgetManager m, int[] ids) { push(c); }
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (a != null && a.startsWith("kye.w.")) { command(c, a, i.getIntExtra("n", 0)); return; }
            super.onReceive(c, i);
        }
    }

    static final Class<?>[] ALL = { Mini.class, PlayerW.class, Glass.class, Big.class };
    static final int[] LAYOUTS = { R.layout.w_mini, R.layout.w_player, R.layout.w_glass, R.layout.w_big };

    /** Przycisk na widgecie: gdy usługa działa, steruje nią od razu; gdy nie, uruchamia ją (dozwolone po dotknięciu widgetu). */
    static void command(Context c, String a, int n) {
        KyeService k = KyeService.inst;
        if (k != null && k.player != null) { k.widgetCmd(a, n); return; }
        Intent s = new Intent(c, KyeService.class).setAction(a).putExtra("n", n);
        try { if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(s); else c.startService(s); }
        catch (Exception e) {
            Intent o = new Intent(Intent.ACTION_VIEW, Uri.parse("killyourears://play"), c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { c.startActivity(o); } catch (Exception x) { }
        }
    }

    private static PendingIntent pi(Context c, Class<?> cls, String a, int n) {
        Intent i = new Intent(c, cls).setAction(a).putExtra("n", n);
        return PendingIntent.getBroadcast(c, (a.hashCode() * 31 + n) * 7 + cls.getSimpleName().hashCode(), i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static boolean knowsStation(Context c) {
        try { android.content.SharedPreferences p = c.getSharedPreferences("lib", Context.MODE_PRIVATE);
            return new JSONArray(p.getString("rec", "[]")).length() > 0 || new JSONArray(p.getString("fav", "[]")).length() > 0; } catch (Exception e) { return false; }
    }

    // ---------- stan pokazywany na widgecie ----------
    private static String lastKey = "";
    private static Bitmap art; private static String artKey = "";

    static void push(Context c) {
        try {
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            KyeService k = KyeService.inst;
            boolean playing = false; String title = null, sub = null; MediaMetadata md = null;
            if (k != null && k.player != null) {
                Player p = k.player;
                playing = p.getPlayWhenReady() && p.getPlaybackState() != Player.STATE_IDLE && p.getPlaybackState() != Player.STATE_ENDED;
                MediaItem it = p.getCurrentMediaItem();
                if (it != null) { md = it.mediaMetadata; title = s(md.title); sub = s(md.artist); if (sub.isEmpty()) sub = s(md.albumTitle); }
            }
            if (title == null || title.isEmpty()) {
                try { JSONArray r = new JSONArray(c.getSharedPreferences("lib", Context.MODE_PRIVATE).getString("rec", "[]"));
                    if (r.length() > 0) { title = r.getJSONObject(0).optString("name"); sub = "Dotknij ▶, aby grać"; } } catch (Exception e) { }
            }
            if (title == null || title.isEmpty()) { title = "KILL YOUR EARS"; sub = "Otwórz aplikację i wybierz stację"; }
            if (sub == null) sub = "";
            String newArtKey = md == null ? "" : (md.artworkData != null ? "d" + java.util.Arrays.hashCode(md.artworkData) : md.artworkUri != null ? md.artworkUri.toString() : "");
            if (!newArtKey.equals(artKey)) { artKey = newArtKey; art = null; loadArt(c, md, newArtKey); }
            String favs = favNames(c);
            String key = playing + "|" + title + "|" + sub + "|" + artKey + (art != null) + "|" + favs + "|" + knowsStation(c);
            boolean same = key.equals(lastKey); lastKey = key;
            for (int w = 0; w < ALL.length; w++) {
                int[] ids = m.getAppWidgetIds(new ComponentName(c, ALL[w]));
                if (ids.length == 0) continue;
                RemoteViews v = new RemoteViews(c.getPackageName(), LAYOUTS[w]);
                v.setTextViewText(R.id.w_title, title);
                v.setTextViewText(R.id.w_sub, sub);
                v.setImageViewResource(R.id.w_play, playing ? R.drawable.ic_w_pause : R.drawable.ic_w_play);
                boolean canPlay = (k != null && k.player != null && k.player.getCurrentMediaItem() != null) || knowsStation(c);
                PendingIntent open = PendingIntent.getActivity(c, 9, new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                v.setOnClickPendingIntent(R.id.w_root, open);
                v.setOnClickPendingIntent(R.id.w_play, canPlay ? pi(c, ALL[w], A_TOGGLE, 0) : open);
                if (LAYOUTS[w] != R.layout.w_mini) {
                    v.setOnClickPendingIntent(R.id.w_next, canPlay ? pi(c, ALL[w], A_NEXT, 0) : open);
                    v.setOnClickPendingIntent(R.id.w_prev, canPlay ? pi(c, ALL[w], A_PREV, 0) : open);
                }
                if (LAYOUTS[w] == R.layout.w_player || LAYOUTS[w] == R.layout.w_big) {
                    if (art != null) v.setImageViewBitmap(R.id.w_art, art); else v.setImageViewResource(R.id.w_art, R.drawable.ic_w_radio);
                }
                if (LAYOUTS[w] == R.layout.w_big) {
                    String[] fn = favs.isEmpty() ? new String[0] : favs.split("\n");
                    int[] fid = { R.id.w_f0, R.id.w_f1, R.id.w_f2, R.id.w_f3 };
                    for (int i = 0; i < 4; i++) {
                        if (i < fn.length) { v.setViewVisibility(fid[i], android.view.View.VISIBLE); v.setTextViewText(fid[i], "★ " + fn[i]); v.setOnClickPendingIntent(fid[i], pi(c, ALL[w], A_FAV, i)); }
                        else v.setViewVisibility(fid[i], i == 0 && fn.length == 0 ? android.view.View.VISIBLE : android.view.View.INVISIBLE);
                    }
                    if (fn.length == 0) { v.setTextViewText(R.id.w_f0, "Dodaj stacje do ulubionych ★"); v.setOnClickPendingIntent(R.id.w_f0, open); }
                }
                m.updateAppWidget(ids, v);
            }
        } catch (Exception e) { }
    }

    /** Wywoływane przy każdej zmianie stanu: odświeża tylko, gdy coś się zmieniło. */
    static void maybePush(Context c) {
        KyeService k = KyeService.inst;
        String t = "";
        if (k != null && k.player != null) { MediaItem it = k.player.getCurrentMediaItem(); Player p = k.player;
            t = p.getPlayWhenReady() + "|" + p.getPlaybackState() + "|" + (it == null ? "" : s(it.mediaMetadata.title) + s(it.mediaMetadata.artist) + (it.mediaMetadata.artworkData != null ? it.mediaMetadata.artworkData.length : 0) + it.mediaMetadata.artworkUri); }
        if (t.equals(lastState)) return; lastState = t; push(c);
    }
    private static String lastState = "#";

    private static String s(CharSequence x) { return x == null ? "" : x.toString(); }

    static String favNames(Context c) {
        StringBuilder b = new StringBuilder();
        try { JSONArray a = new JSONArray(c.getSharedPreferences("lib", Context.MODE_PRIVATE).getString("fav", "[]"));
            for (int i = 0; i < a.length() && i < 4; i++) { if (b.length() > 0) b.append('\n'); b.append(a.getJSONObject(i).optString("name").replace('\n', ' ')); } } catch (Exception e) { }
        return b.toString();
    }

    private static void loadArt(Context c, MediaMetadata md, String key) {
        if (md == null) return;
        final byte[] data = md.artworkData; final Uri uri = md.artworkUri;
        if (data == null && (uri == null || !String.valueOf(uri).startsWith("http"))) return;
        new Thread(() -> {
            Bitmap b = null;
            try {
                if (data != null) b = BitmapFactory.decodeByteArray(data, 0, data.length);
                else { HttpURLConnection h = (HttpURLConnection) new URL(uri.toString()).openConnection(); h.setConnectTimeout(8000); h.setReadTimeout(8000);
                    try (InputStream in = h.getInputStream()) { b = BitmapFactory.decodeStream(in); } }
            } catch (Exception e) { }
            if (b == null) return;
            Bitmap r = round(b, 220);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> { if (key.equals(artKey)) { art = r; lastKey = ""; push(c); } });
        }).start();
    }

    private static Bitmap round(Bitmap src, int size) {
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out); Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        Path clip = new Path(); clip.addRoundRect(new RectF(0, 0, size, size), size * 0.18f, size * 0.18f, Path.Direction.CW); cv.clipPath(clip);
        int s = Math.min(src.getWidth(), src.getHeight());
        android.graphics.Rect from = new android.graphics.Rect((src.getWidth() - s) / 2, (src.getHeight() - s) / 2, (src.getWidth() + s) / 2, (src.getHeight() + s) / 2);
        cv.drawBitmap(src, from, new RectF(0, 0, size, size), p);
        return out;
    }
}
