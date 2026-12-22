package tv.strzyga.killyourears;

import android.app.PendingIntent;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Metadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.metadata.icy.IcyInfo;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.LibraryResult;
import androidx.media3.session.MediaLibraryService;
import androidx.media3.session.MediaSession;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Silnik odtwarzania: radio i pliki grają natywnie (stabilny bufor, praca w tle, Android Auto, powiadomienie). */
@OptIn(markerClass = UnstableApi.class)
public class KyeService extends MediaLibraryService {
    static KyeService inst;
    static MainActivity act;
    static final Dsp dsp = new Dsp();
    ExoPlayer player;
    private MediaLibrarySession session;
    private Handler h;
    private String icy = "";
    private int retries = 0;
    private MediaItem cur;

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        h = new Handler(Looper.getMainLooper());
        DefaultRenderersFactory rf = new DefaultRenderersFactory(this) {
            @Override
            protected AudioSink buildAudioSink(Context c, boolean enableFloatOutput, boolean enableParams) {
                return new DefaultAudioSink.Builder(c).setAudioProcessors(new AudioProcessor[]{ dsp }).setEnableFloatOutput(false).setEnableAudioTrackPlaybackParams(enableParams).build();
            }
        };
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true).setUserAgent("KillYourEars/1.0").setConnectTimeoutMs(15000).setReadTimeoutMs(30000);
        player = new ExoPlayer.Builder(this, rf)
            // Zrywy sieci (tunel, zmiana nadajnika): pobieranie ponawiane w tle, a muzyka gra dalej z bufora.
            .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, http))
                .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy() {
                    @Override public long getRetryDelayMsFor(LoadErrorHandlingPolicy.LoadErrorInfo i) {
                        long d = super.getRetryDelayMsFor(i);
                        return d == C.TIME_UNSET ? d : Math.min(3000, 400L * i.errorCount);
                    }
                    @Override public int getMinimumLoadableRetryCount(int dataType) { return Integer.MAX_VALUE; }
                }))
            // Radio na żywo: start po zebraniu 6 s zapasu (po zacięciu 10 s), żeby krótkie dziury w sieci były niesłyszalne.
            .setLoadControl(new DefaultLoadControl.Builder().setBufferDurationsMs(30000, 90000, 6000, 10000).setPrioritizeTimeOverSizeThresholds(true).build())
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build();
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int s) { if (s == Player.STATE_READY) retries = 0; emit(); }
            @Override public void onIsPlayingChanged(boolean p) { emit(); }
            @Override public void onMediaItemTransition(@Nullable MediaItem item, int reason) { if (item != null) cur = item; icy = ""; emit(); }
            @Override public void onMetadata(Metadata m) {
                for (int i = 0; i < m.length(); i++) {
                    Metadata.Entry e = m.get(i);
                    if (e instanceof IcyInfo && ((IcyInfo) e).title != null) {
                        String t = ((IcyInfo) e).title.trim();
                        if (!t.equals(icy)) { icy = t; showIcy(); emit(); }
                    }
                }
            }
            @Override public void onPlayerError(PlaybackException e) {
                if (isRadio() && retries < 60) {   // w samochodzie sieć potrafi zniknąć na długo: próbuj dalej
                    retries++;
                    h.postDelayed(() -> { if (player != null) { player.prepare(); player.play(); } }, Math.min(8000, 1000L * retries));
                    send("{\"st\":\"buffering\",\"retry\":" + retries + "}");
                } else send("{\"st\":\"error\",\"msg\":" + JSONObject.quote(String.valueOf(e.getErrorCodeName())) + "}");
            }
        });
        session = new MediaLibrarySession.Builder(this, player, new Cb())
            .setSessionActivity(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
            .build();
        DefaultMediaNotificationProvider np = new DefaultMediaNotificationProvider(this);
        np.setSmallIcon(R.drawable.ic_note);
        setMediaNotificationProvider(np);
        h.postDelayed(tick, 1000);
    }

    /* Co sekundę stan dla ekranu tylko wtedy, gdy aplikacja jest widoczna. W tle zegar całkiem stoi (zero wybudzeń). */
    private final Runnable tick = new Runnable() { @Override public void run() { if (!MainActivity.fg) return; if (player != null && player.isPlaying()) emit(); if (h != null) h.postDelayed(this, 1000); } };
    void startTick() { if (h == null) return; h.removeCallbacks(tick); h.postDelayed(tick, 1000); }

    /* Przyciski widgetu, gdy usługa nie działała: Widgets uruchamia ją z akcją kye.w.* */
    @Override public int onStartCommand(@Nullable Intent i, int flags, int startId) {
        if (i != null && i.getAction() != null && i.getAction().startsWith("kye.w.")) { final String a = i.getAction(); final int n = i.getIntExtra("n", 0); h.post(() -> widgetCmd(a, n)); }
        return super.onStartCommand(i, flags, startId);
    }

    void widgetCmd(String a, int n) {
        if (player == null) return;
        try {
            MediaItem m = player.getCurrentMediaItem();
            if (a.equals(Widgets.A_TOGGLE)) {
                if (m == null) { playLast(); return; }
                if (player.getPlayWhenReady() && player.getPlaybackState() != Player.STATE_IDLE) player.pause();
                else { if (player.getPlaybackState() == Player.STATE_IDLE || player.getPlaybackState() == Player.STATE_ENDED) player.prepare(); player.play(); }
            } else if (a.equals(Widgets.A_NEXT) || a.equals(Widgets.A_PREV)) {
                boolean nx = a.equals(Widgets.A_NEXT);
                MainActivity ac = act;
                if (m != null && !isRadio() && ac != null && ac.web != null) { ac.web.evaluateJavascript("window.__kyeCmd&&__kyeCmd('" + (nx ? "next" : "prev") + "')", null); return; }
                stepStation(nx ? 1 : -1);
            } else if (a.equals(Widgets.A_FAV)) playStationAt("fav", n);
        } catch (Exception e) { }
        Widgets.maybePush(this);
    }

    /** Następna / poprzednia stacja z ulubionych (gdy brak ulubionych: z ostatnio słuchanych). */
    private void stepStation(int d) {
        try {
            String key = new JSONArray(prefs().getString("fav", "[]")).length() > 0 ? "fav" : "rec";
            JSONArray l = new JSONArray(prefs().getString(key, "[]"));
            if (l.length() == 0) return;
            MediaItem m = player.getCurrentMediaItem(); String curId = m == null ? "" : m.mediaId;
            int at = -1;
            for (int i = 0; i < l.length(); i++) { String id = l.getJSONObject(i).optString("id"); if (!id.startsWith("s:")) id = "s:" + id; if (id.equals(curId)) { at = i; break; } }
            int nx = at < 0 ? (d > 0 ? 0 : l.length() - 1) : ((at + d) % l.length() + l.length()) % l.length();
            playStationAt(key, nx);
        } catch (Exception e) { }
    }

    private void playStationAt(String key, int n) {
        try {
            JSONArray l = new JSONArray(prefs().getString(key, "[]"));
            if (n < 0 || n >= l.length()) return;
            JSONObject s = l.getJSONObject(n);
            String id = s.optString("id"); if (!id.startsWith("s:")) id = "s:" + id;
            play(new JSONObject().put("kind", "radio").put("id", id).put("uri", s.optString("url")).put("title", s.optString("name")).put("sub", s.optString("tags")).put("art", s.optString("icon")).toString());
        } catch (Exception e) { }
    }

    @Nullable @Override public MediaLibrarySession onGetSession(MediaSession.ControllerInfo c) { return session; }

    @Override public void onTaskRemoved(@Nullable Intent i) { if (player == null || !player.getPlayWhenReady()) stopSelf(); }

    @Override public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (session != null) session.release();
        if (player != null) player.release();
        player = null; session = null; inst = null;
        Widgets.push(this);
        super.onDestroy();
    }

    boolean isRadio() { MediaItem m = player.getCurrentMediaItem(); return m != null && m.mediaId.startsWith("s:"); }

    private void showIcy() {
        MediaItem m = player.getCurrentMediaItem();
        if (m == null || !isRadio()) return;
        MediaMetadata md = m.mediaMetadata.buildUpon().setArtist(icy.isEmpty() ? m.mediaMetadata.albumTitle : icy).build();
        try { player.replaceMediaItem(player.getCurrentMediaItemIndex(), m.buildUpon().setMediaMetadata(md).build()); } catch (Exception e) { }
    }

    void emit() {
        if (player == null) return;
        int s = player.getPlaybackState();
        String st = player.isPlaying() ? "playing" : s == Player.STATE_BUFFERING ? "buffering" : s == Player.STATE_ENDED ? "ended" : s == Player.STATE_IDLE ? "idle" : "paused";
        if (st.equals("ended") && isRadio()) st = "buffering";
        MediaItem m = player.getCurrentMediaItem();
        long dur = player.getDuration();
        StringBuilder o = new StringBuilder("{\"st\":\"").append(st).append("\",\"pos\":").append(player.getCurrentPosition())
            .append(",\"dur\":").append(dur == C.TIME_UNSET ? -1 : dur)
            .append(",\"id\":").append(JSONObject.quote(m == null ? "" : m.mediaId))
            .append(",\"icy\":").append(JSONObject.quote(icy)).append('}');
        send(o.toString());
        Widgets.maybePush(this);
    }

    private void send(String json) {
        MainActivity a = act;
        if (a == null || a.web == null) return;
        a.runOnUiThread(() -> { if (a.web != null) a.web.evaluateJavascript("window.__kyeEv&&window.__kyeEv(" + json + ")", null); });
    }

    // ---------- sterowanie ze strony ----------
    /** Linki .pls/.m3u/.asx z innych programów: pobierz listę i weź pierwszy adres strumienia. */
    static boolean isPl(String u) { String l = u == null ? "" : u.toLowerCase(java.util.Locale.ROOT).split("[?#]")[0]; return !l.endsWith(".m3u8") && (l.endsWith(".pls") || l.endsWith(".m3u") || l.endsWith(".asx") || l.endsWith(".xspf") || l.endsWith(".ram")); }
    static String resolvePl(String u) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(8000); c.setInstanceFollowRedirects(true); c.setRequestProperty("User-Agent", "KillYourEars/1.0");
            java.io.InputStream in = c.getInputStream(); byte[] buf = new byte[65536]; int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            String t = new String(buf, 0, n, "UTF-8");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)File\\d+\\s*=\\s*(https?://\\S+)").matcher(t);
            if (m.find()) return m.group(1).trim();
            m = java.util.regex.Pattern.compile("(?i)(?:href|location)\\s*=?\\s*[\"'>]?\\s*(https?://[^\"'<\\s]+)").matcher(t);
            if (m.find()) return m.group(1).trim();
            m = java.util.regex.Pattern.compile("(?m)^\\s*(https?://\\S+)").matcher(t);
            if (m.find()) return m.group(1).trim();
        } catch (Exception e) { } finally { if (c != null) c.disconnect(); }
        return u;
    }

    void play(String json) {
        try {
            JSONObject j0 = new JSONObject(json);
            String u0 = j0.optString("uri");
            if (isPl(u0)) {
                new Thread(() -> {
                    String r = resolvePl(u0);
                    h.post(() -> { try { j0.put("uri", r); play2(j0); } catch (Exception e) { } });
                }).start();
                return;
            }
            play2(j0);
        } catch (Exception e) { send("{\"st\":\"error\",\"msg\":\"bad\"}"); }
    }

    private void play2(JSONObject j) {
        try {
            boolean radio = j.optString("kind").equals("radio");
            MediaItem it = build(j.optString("id"), j.optString("uri"), j.optString("title"), j.optString("sub"), j.optString("art"), radio);
            // Pliki z telefonu nie potrzebują blokady Wi-Fi: trzymamy ją tylko dla radia.
            try { player.setWakeMode(radio ? C.WAKE_MODE_NETWORK : C.WAKE_MODE_LOCAL); } catch (Exception e) { }
            if (j.optString("kind").equals("radio")) remember(j);
            retries = 0; icy = ""; cur = it;
            if (radio) { player.setRepeatMode(Player.REPEAT_MODE_OFF); player.setShuffleModeEnabled(false); }
            player.setMediaItem(it);
            player.prepare();
            player.play();
        } catch (Exception e) { send("{\"st\":\"error\",\"msg\":\"bad\"}"); }
    }

    /** Cała lista utworów naraz: telefon sam przechodzi do następnego, także przy wygaszonym ekranie. */
    void queue(String json) {
        try {
            JSONObject o = new JSONObject(json); JSONArray a = o.getJSONArray("items");
            ArrayList<MediaItem> l = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) { JSONObject j = a.getJSONObject(i); l.add(build(j.optString("id"), j.optString("uri"), j.optString("title"), j.optString("sub"), "", false)); }
            if (l.isEmpty()) return;
            try { player.setWakeMode(C.WAKE_MODE_LOCAL); } catch (Exception e) { }
            retries = 0; icy = "";
            int at = Math.max(0, Math.min(l.size() - 1, o.optInt("index", 0)));
            player.setMediaItems(l, at, 0); cur = l.get(at);
            int rep = o.optInt("rep", 0);
            player.setRepeatMode(rep == 2 ? Player.REPEAT_MODE_ONE : rep == 1 ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
            player.setShuffleModeEnabled(o.optBoolean("shuf", false));
            player.prepare(); player.play();
        } catch (Exception e) { send("{\"st\":\"error\",\"msg\":\"bad\"}"); }
    }

    /** Okładka do powiadomienia / ekranu blokady / samochodu: bajty obrazka albo adres. */
    void setArt(String b64, String url) {
        MediaItem m = player.getCurrentMediaItem();
        if (m == null) return;
        MediaMetadata.Builder b = m.mediaMetadata.buildUpon();
        try {
            if (b64 != null && !b64.isEmpty()) { b.setArtworkData(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), MediaMetadata.PICTURE_TYPE_FRONT_COVER); b.setArtworkUri(null); }
            else if (url != null && url.startsWith("http")) { b.setArtworkUri(Uri.parse(url)); b.setArtworkData(null, null); }
            else return;
            player.replaceMediaItem(player.getCurrentMediaItemIndex(), m.buildUpon().setMediaMetadata(b.build()).build());
            Widgets.maybePush(this);
        } catch (Exception e) { }
    }

    void playLast() {
        try {
            JSONArray a = new JSONArray(prefs().getString("rec", "[]"));
            if (a.length() == 0) return;
            JSONObject s = a.getJSONObject(0);
            JSONObject j = new JSONObject().put("kind", "radio").put("id", s.optString("id")).put("uri", s.optString("url")).put("title", s.optString("name")).put("sub", s.optString("tags")).put("art", s.optString("icon"));
            play(j.toString());
        } catch (Exception e) { }
    }

    static Uri toUri(String u) {
        if (u.startsWith("https://kye.proxy/m?id=")) {
            try { return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(Uri.parse(u).getQueryParameter("id"))); } catch (Exception e) { }
        }
        return Uri.parse(u);
    }

    static MediaItem build(String id, String uri, String title, String sub, String art, boolean radio) {
        MediaMetadata.Builder md = new MediaMetadata.Builder().setTitle(title).setArtist(sub).setAlbumTitle(sub)
            .setIsPlayable(true).setIsBrowsable(false).setMediaType(radio ? MediaMetadata.MEDIA_TYPE_RADIO_STATION : MediaMetadata.MEDIA_TYPE_MUSIC);
        if (art != null && art.startsWith("http")) md.setArtworkUri(Uri.parse(art));
        MediaItem.Builder b = new MediaItem.Builder().setMediaId(id).setMediaMetadata(md.build());
        if (uri != null && !uri.isEmpty()) b.setUri(toUri(uri));
        return b.build();
    }

    // ---------- biblioteka dla samochodu (Android Auto) ----------
    private SharedPreferences prefs() { return getSharedPreferences("lib", MODE_PRIVATE); }

    private void remember(JSONObject j) {
        try {
            JSONArray old = new JSONArray(prefs().getString("rec", "[]")), n = new JSONArray();
            JSONObject e = new JSONObject().put("id", j.optString("id")).put("name", j.optString("title")).put("url", j.optString("uri")).put("icon", j.optString("art")).put("tags", j.optString("sub"));
            n.put(e);
            for (int i = 0; i < old.length() && n.length() < 20; i++) if (!old.getJSONObject(i).optString("id").equals(e.optString("id"))) n.put(old.getJSONObject(i));
            prefs().edit().putString("rec", n.toString()).apply();
        } catch (Exception x) { }
    }

    static void setLib(Context c, String json) {
        try { JSONObject o = new JSONObject(json); c.getSharedPreferences("lib", MODE_PRIVATE).edit().putString("fav", o.optJSONArray("fav") == null ? "[]" : o.optJSONArray("fav").toString()).apply(); } catch (Exception e) { }
        Widgets.push(c);
    }

    private List<MediaItem> list(String key) {
        ArrayList<MediaItem> l = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs().getString(key, "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject s = a.getJSONObject(i);
                String id = s.optString("id"); if (!id.startsWith("s:")) id = "s:" + id;
                l.add(build(id, s.optString("url"), s.optString("name"), s.optString("tags"), s.optString("icon"), true));
            }
        } catch (Exception e) { }
        return l;
    }

    private static MediaItem folder(String id, String title) {
        return new MediaItem.Builder().setMediaId(id).setMediaMetadata(new MediaMetadata.Builder().setTitle(title)
            .setIsBrowsable(true).setIsPlayable(false).setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS).build()).build();
    }

    private MediaItem find(String id) {
        for (MediaItem m : list("fav")) if (m.mediaId.equals(id)) return m;
        for (MediaItem m : list("rec")) if (m.mediaId.equals(id)) return m;
        return null;
    }

    private class Cb implements MediaLibrarySession.Callback {
        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetLibraryRoot(MediaLibrarySession s, MediaSession.ControllerInfo b, @Nullable LibraryParams p) {
            return Futures.immediateFuture(LibraryResult.ofItem(folder("root", "KILL YOUR EARS"), p));
        }
        @Override
        public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetChildren(MediaLibrarySession s, MediaSession.ControllerInfo b, String parent, int page, int size, @Nullable LibraryParams p) {
            List<MediaItem> l;
            if (parent.equals("root")) { l = new ArrayList<>(); l.add(folder("fav", "Ulubione stacje")); l.add(folder("rec", "Ostatnio słuchane")); }
            else if (parent.equals("fav") || parent.equals("rec")) l = list(parent);
            else l = new ArrayList<>();
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(l), p));
        }
        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetItem(MediaLibrarySession s, MediaSession.ControllerInfo b, String id) {
            MediaItem m = find(id);
            return Futures.immediateFuture(m != null ? LibraryResult.ofItem(m, null) : LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
        }
        @Override
        public ListenableFuture<List<MediaItem>> onAddMediaItems(MediaSession s, MediaSession.ControllerInfo c, List<MediaItem> items) {
            ArrayList<MediaItem> out = new ArrayList<>();
            for (MediaItem m : items) {
                if (m.localConfiguration != null) { out.add(m); continue; }
                MediaItem f = find(m.mediaId);
                if (f != null) out.add(f);
            }
            retries = 0;
            return Futures.immediateFuture(out);
        }
    }
}
