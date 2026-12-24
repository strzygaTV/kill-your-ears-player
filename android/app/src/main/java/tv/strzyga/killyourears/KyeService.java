package tv.strzyga.killyourears;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.database.Cursor;
import android.media.AudioManager;
import android.os.Build;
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
import androidx.media3.common.ForwardingPlayer;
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
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
            @Override public void onMediaItemTransition(@Nullable MediaItem item, int reason) { if (item != null) { cur = item; if (!isRadio()) logPlay("f", String.valueOf(item.mediaMetadata.title), String.valueOf(item.mediaMetadata.artist == null ? "" : item.mediaMetadata.artist)); } icy = ""; emit(); }
            @Override public void onMetadata(Metadata m) {
                for (int i = 0; i < m.length(); i++) {
                    Metadata.Entry e = m.get(i);
                    if (e instanceof IcyInfo && ((IcyInfo) e).title != null) {
                        String t = ((IcyInfo) e).title.trim();
                        if (!t.equals(icy)) { icy = t; showIcy(); emit(); MediaItem ci = player.getCurrentMediaItem(); if (ci != null && t.length() > 2) logPlay("r", t, String.valueOf(ci.mediaMetadata.title)); }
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
        // Następny / poprzedni także dla radia (kierownica w aucie, powiadomienie, słuchawki): przełącza ulubione stacje.
        Player sp = new ForwardingPlayer(player) {
            private boolean nav(int c) { return c == COMMAND_SEEK_TO_NEXT || c == COMMAND_SEEK_TO_PREVIOUS || c == COMMAND_SEEK_TO_NEXT_MEDIA_ITEM || c == COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM; }
            @Override public Player.Commands getAvailableCommands() { return super.getAvailableCommands().buildUpon().addAll(COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build(); }
            @Override public boolean isCommandAvailable(int c) { return nav(c) || super.isCommandAvailable(c); }
            @Override public void seekToNext() { if (isRadio()) stepStation(1); else super.seekToNext(); }
            @Override public void seekToPrevious() { if (isRadio()) stepStation(-1); else super.seekToPrevious(); }
            @Override public void seekToNextMediaItem() { if (isRadio()) stepStation(1); else super.seekToNextMediaItem(); }
            @Override public void seekToPreviousMediaItem() { if (isRadio()) stepStation(-1); else super.seekToPreviousMediaItem(); }
        };
        session = new MediaLibrarySession.Builder(this, sp, new Cb())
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
        if (i != null && "kye.alarm".equals(i.getAction())) h.post(this::fireAlarm);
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

    private static MediaItem folder(String id, String title) { return folder(id, title, MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS); }
    private static MediaItem folder(String id, String title, int type) {
        return new MediaItem.Builder().setMediaId(id).setMediaMetadata(new MediaMetadata.Builder().setTitle(title)
            .setIsBrowsable(true).setIsPlayable(false).setMediaType(type).build()).build();
    }

    private MediaItem find(String id) {
        for (MediaItem m : list("fav")) if (m.mediaId.equals(id)) return m;
        for (MediaItem m : list("rec")) if (m.mediaId.equals(id)) return m;
        if (id.startsWith("t:")) { loadLib(); return tracks.get(id); }
        return null;
    }


    // ---------- historia utworów (radio i pliki), także gdy ekran jest wyłączony ----------
    private void logPlay(String kind, String title, String src) {
        try {
            if (title == null || title.isEmpty() || title.equals("null")) return;
            SharedPreferences p = prefs();
            JSONArray a = new JSONArray(p.getString("hist", "[]"));
            if (a.length() > 0) { JSONObject l = a.getJSONObject(a.length() - 1); if (l.optString("t").equals(title) && l.optString("s").equals(src)) return; }
            a.put(new JSONObject().put("t", title).put("s", src == null || src.equals("null") ? "" : src).put("at", System.currentTimeMillis()).put("k", kind));
            JSONArray b = a;
            if (a.length() > 400) { b = new JSONArray(); for (int i = a.length() - 400; i < a.length(); i++) b.put(a.get(i)); }
            p.edit().putString("hist", b.toString()).apply();
        } catch (Exception e) { }
    }
    static synchronized String takeHist(Context c) {
        SharedPreferences p = c.getSharedPreferences("lib", MODE_PRIVATE);
        String s = p.getString("hist", "[]");
        p.edit().putString("hist", "[]").apply();
        return s;
    }

    // ---------- wyłącznik czasowy: łagodne ściszenie przez 30 s i pauza ----------
    private float volKeep = -1f;
    private int fadeStep = 0;
    private final Runnable fadeR = new Runnable() { @Override public void run() {
        if (player == null) return;
        if (volKeep < 0) volKeep = player.getVolume();
        fadeStep++;
        player.setVolume(volKeep * Math.max(0f, 1f - fadeStep / 30f));
        if (fadeStep >= 30) { player.pause(); player.setVolume(volKeep); volKeep = -1f; fadeStep = 0; send("{\"sleep\":0}"); }
        else h.postDelayed(this, 1000);
    } };
    void sleep(double ms) {
        h.removeCallbacks(fadeR);
        if (volKeep >= 0 && player != null) player.setVolume(volKeep);
        volKeep = -1f; fadeStep = 0;
        if (ms > 0) h.postDelayed(fadeR, Math.max(0L, (long) ms - 30000L));
    }

    // ---------- budzik: ulubiona stacja o wybranej godzinie ----------
    static void alarmSet(Context c, String json) {
        c.getSharedPreferences("lib", MODE_PRIVATE).edit().putString("alarm", json == null ? "{}" : json).apply();
        scheduleAlarm(c);
    }
    static PendingIntent alarmPi(Context c) {
        Intent i = new Intent(c, KyeService.class).setAction("kye.alarm");
        int f = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        return Build.VERSION.SDK_INT >= 26 ? PendingIntent.getForegroundService(c, 7, i, f) : PendingIntent.getService(c, 7, i, f);
    }
    static long nextAlarm(JSONObject a) {
        JSONArray d = a.optJSONArray("days");
        boolean any = false;
        if (d != null) for (int i = 0; i < 7; i++) any |= d.optBoolean(i);
        Calendar c = Calendar.getInstance();
        c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        c.set(Calendar.HOUR_OF_DAY, a.optInt("h", 7)); c.set(Calendar.MINUTE, a.optInt("m", 0));
        for (int k = 0; k < 9; k++) {
            if (c.getTimeInMillis() > System.currentTimeMillis() + 1000 && (!any || d.optBoolean(c.get(Calendar.DAY_OF_WEEK) - 1))) return c.getTimeInMillis();
            c.add(Calendar.DAY_OF_MONTH, 1);
        }
        return -1;
    }
    static void scheduleAlarm(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            PendingIntent pi = alarmPi(c);
            am.cancel(pi);
            JSONObject a = new JSONObject(c.getSharedPreferences("lib", MODE_PRIVATE).getString("alarm", "{}"));
            if (!a.optBoolean("on")) return;
            long t = nextAlarm(a);
            if (t <= 0) return;
            PendingIntent show = PendingIntent.getActivity(c, 8, new Intent(c, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
            try { am.setAlarmClock(new AlarmManager.AlarmClockInfo(t, show), pi); }
            catch (SecurityException e) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi); }
        } catch (Exception e) { }
    }
    private void fireAlarm() {
        try {
            SharedPreferences p = prefs();
            JSONObject a = new JSONObject(p.getString("alarm", "{}"));
            JSONArray d = a.optJSONArray("days"); boolean any = false;
            if (d != null) for (int i = 0; i < 7; i++) any |= d.optBoolean(i);
            if (!any) { a.put("on", false); p.edit().putString("alarm", a.toString()).apply(); }
            scheduleAlarm(this);
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                int mx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), want = Math.round(mx * Math.max(10, Math.min(100, a.optInt("vol", 50))) / 100f);
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) < want) am.setStreamVolume(AudioManager.STREAM_MUSIC, want, 0);
            } catch (Exception e) { }
            JSONObject s = a.optJSONObject("st");
            h.removeCallbacks(fadeR); volKeep = -1f; fadeStep = 0;
            player.setVolume(0.15f);
            if (s != null) {
                String id = s.optString("id"); if (!id.startsWith("s:")) id = "s:" + id;
                play(new JSONObject().put("kind", "radio").put("id", id).put("uri", s.optString("url")).put("title", s.optString("name")).put("sub", s.optString("tags")).put("art", s.optString("icon")).toString());
            } else playLast();
            final int[] k = {0};
            h.postDelayed(new Runnable() { @Override public void run() { if (player == null) return; k[0]++; player.setVolume(Math.min(1f, 0.15f + k[0] * 0.85f / 40f)); if (k[0] < 40) h.postDelayed(this, 1500); } }, 1500);
            send("{\"alarm\":1}");
        } catch (Exception e) { playLast(); }
    }

    // ---------- nagrywanie radia do Muzyka/KillYourEars ----------
    private volatile boolean recOn = false;
    void rec(String json) {
        if (json == null || json.isEmpty()) { recOn = false; return; }
        if (recOn) return;
        try {
            JSONObject j = new JSONObject(json);
            final String u = j.optString("url"), n = j.optString("name", "Radio").replaceAll("[\\\\/:*?\"<>|]+", " ").trim();
            recOn = true;
            new Thread(() -> recordRun(u, n.isEmpty() ? "Radio" : n)).start();
        } catch (Exception e) { recOn = false; }
    }
    private void recordRun(String u0, String name) {
        java.net.HttpURLConnection c = null; java.io.OutputStream out = null; Uri item = null; long n = 0; String where = "";
        try {
            String u = isPl(u0) ? resolvePl(u0) : u0;
            for (int k = 0; k < 6; k++) {
                c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                c.setConnectTimeout(15000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(false); c.setRequestProperty("User-Agent", "KillYourEars/1.0");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) { u = new java.net.URL(new java.net.URL(u), c.getHeaderField("Location")).toString(); c.disconnect(); c = null; continue; }
                break;
            }
            if (c == null) throw new Exception("redirect");
            String ct = c.getContentType() == null ? "audio/mpeg" : c.getContentType().toLowerCase(java.util.Locale.ROOT);
            String ext = ct.contains("aac") || ct.contains("mp4") ? "aac" : ct.contains("ogg") || ct.contains("opus") ? "ogg" : ct.contains("flac") ? "flac" : "mp3";
            String mime = ext.equals("mp3") ? "audio/mpeg" : ext.equals("aac") ? "audio/aac" : ext.equals("ogg") ? "audio/ogg" : "audio/flac";
            String fn = name + "." + ext;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, fn);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/KillYourEars");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                item = getContentResolver().insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                out = getContentResolver().openOutputStream(item);
                where = "Muzyka/KillYourEars/" + fn;
            } else {
                java.io.File d = new java.io.File(getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC), "KillYourEars");
                d.mkdirs();
                out = new java.io.FileOutputStream(new java.io.File(d, fn));
                where = d.getAbsolutePath() + "/" + fn;
            }
            send("{\"rec\":\"on\",\"path\":" + JSONObject.quote(where) + "}");
            java.io.InputStream in = c.getInputStream(); byte[] b = new byte[16384]; int r;
            while (recOn && (r = in.read(b)) > 0) { out.write(b, 0, r); n += r; }
        } catch (Exception e) { send("{\"rec\":\"err\",\"msg\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}"); }
        finally {
            try { if (out != null) out.close(); } catch (Exception e) { }
            if (c != null) c.disconnect();
            if (item != null) {
                try {
                    if (n == 0) getContentResolver().delete(item, null, null);
                    else { ContentValues v = new ContentValues(); v.put(MediaStore.MediaColumns.IS_PENDING, 0); getContentResolver().update(item, v, null, null); }
                } catch (Exception e) { }
            }
            recOn = false;
            send("{\"rec\":\"saved\",\"path\":" + JSONObject.quote(where) + ",\"bytes\":" + n + "}");
        }
    }

    // ---------- muzyka z telefonu i wyszukiwanie dla Android Auto ----------
    private long libAt = 0;
    private final LinkedHashMap<String, ArrayList<MediaItem>> lib = new LinkedHashMap<>();
    private final HashMap<String, String> trackDir = new HashMap<>();
    private final HashMap<String, MediaItem> tracks = new HashMap<>();
    private synchronized void loadLib() {
        if (System.currentTimeMillis() - libAt < 120000 && !lib.isEmpty()) return;
        lib.clear(); trackDir.clear(); tracks.clear(); libAt = System.currentTimeMillis();
        boolean q = Build.VERSION.SDK_INT >= 29;
        Uri src = q ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        String[] pr = q ? new String[]{ MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.VOLUME_NAME }
                        : new String[]{ MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.DATA };
        try (Cursor c = getContentResolver().query(src, pr, MediaStore.Audio.Media.DURATION + ">=20000", null, (q ? MediaStore.Audio.Media.RELATIVE_PATH : MediaStore.Audio.Media.DATA) + " COLLATE NOCASE, " + MediaStore.Audio.Media.DISPLAY_NAME + " COLLATE NOCASE")) {
            if (c == null) return;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String title = c.getString(1), artist = c.getString(2), fn = c.getString(3), dir;
                Uri u;
                if (q) { String vol = c.getString(5); dir = c.getString(4); u = ContentUris.withAppendedId(MediaStore.Audio.Media.getContentUri(vol == null ? MediaStore.VOLUME_EXTERNAL_PRIMARY : vol), id); if (vol != null && !vol.equals(MediaStore.VOLUME_EXTERNAL_PRIMARY)) dir = "USB " + vol + "/" + dir; }
                else { String data = c.getString(4); int s = data == null ? -1 : data.lastIndexOf('/'); dir = s > 0 ? data.substring(0, s) : "Muzyka"; u = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id); }
                if (dir == null || dir.isEmpty()) dir = "Muzyka";
                if (dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
                if (artist == null || artist.equals("<unknown>")) artist = "";
                if (title == null || title.isEmpty()) title = fn;
                MediaItem m = build("t:" + id, u.toString(), title, artist, "", false);
                ArrayList<MediaItem> l = lib.get(dir);
                if (l == null) { l = new ArrayList<>(); lib.put(dir, l); }
                l.add(m); trackDir.put(m.mediaId, dir); tracks.put(m.mediaId, m);
            }
        } catch (Exception e) { }
    }
    private static String dirName(String d) {
        String[] p = d.split("/");
        return p.length >= 2 ? p[p.length - 2] + " / " + p[p.length - 1] : d;
    }
    private static String nrm(String s) {
        return java.text.Normalizer.normalize(s == null ? "" : s.toLowerCase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "").replace('ł', 'l');
    }
    private List<MediaItem> search(String q) {
        ArrayList<MediaItem> out = new ArrayList<>();
        String n = nrm(q).trim();
        if (n.isEmpty()) return out;
        ArrayList<String> seen = new ArrayList<>();
        for (String k : new String[]{"fav", "rec"}) for (MediaItem m : list(k)) if (!seen.contains(m.mediaId) && nrm(String.valueOf(m.mediaMetadata.title)).contains(n)) { out.add(m); seen.add(m.mediaId); }
        loadLib();
        for (java.util.Map.Entry<String, ArrayList<MediaItem>> e : lib.entrySet()) {
            boolean dm = nrm(e.getKey()).contains(n);
            for (MediaItem m : e.getValue()) {
                if (out.size() >= 200) return out;
                if (dm || nrm(String.valueOf(m.mediaMetadata.title)).contains(n) || nrm(String.valueOf(m.mediaMetadata.artist)).contains(n)) out.add(m);
            }
        }
        return out;
    }

    private class Cb implements MediaLibrarySession.Callback {
        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetLibraryRoot(MediaLibrarySession s, MediaSession.ControllerInfo b, @Nullable LibraryParams p) {
            return Futures.immediateFuture(LibraryResult.ofItem(folder("root", "KILL YOUR EARS"), p));
        }
        @Override
        public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetChildren(MediaLibrarySession s, MediaSession.ControllerInfo b, String parent, int page, int size, @Nullable LibraryParams p) {
            List<MediaItem> l;
            if (parent.equals("root")) { l = new ArrayList<>(); l.add(folder("fav", "Ulubione stacje")); l.add(folder("rec", "Ostatnio słuchane")); l.add(folder("mus", "Muzyka z telefonu", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)); }
            else if (parent.equals("fav") || parent.equals("rec")) l = list(parent);
            else if (parent.equals("mus")) { loadLib(); l = new ArrayList<>(); for (String d : lib.keySet()) l.add(folder("d:" + d, dirName(d) + " (" + lib.get(d).size() + ")", MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS)); }
            else if (parent.startsWith("d:")) { loadLib(); ArrayList<MediaItem> x = lib.get(parent.substring(2)); l = x == null ? new ArrayList<>() : x; }
            else l = new ArrayList<>();
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(l), p));
        }
        @Override
        public ListenableFuture<LibraryResult<MediaItem>> onGetItem(MediaLibrarySession s, MediaSession.ControllerInfo b, String id) {
            MediaItem m = find(id);
            return Futures.immediateFuture(m != null ? LibraryResult.ofItem(m, null) : LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
        }
        @Override
        public ListenableFuture<LibraryResult<Void>> onSearch(MediaLibrarySession s, MediaSession.ControllerInfo b, String q, @Nullable LibraryParams p) {
            s.notifySearchResultChanged(b, q, search(q).size(), p);
            return Futures.immediateFuture(LibraryResult.ofVoid());
        }
        @Override
        public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetSearchResult(MediaLibrarySession s, MediaSession.ControllerInfo b, String q, int page, int size, @Nullable LibraryParams p) {
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(search(q)), p));
        }
        /** Utwór wybrany w aucie: gra cały jego folder od tego miejsca. */
        @Override
        public ListenableFuture<MediaSession.MediaItemsWithStartPosition> onSetMediaItems(MediaSession s, MediaSession.ControllerInfo c, List<MediaItem> items, int startIndex, long startPos) {
            if (items.size() == 1 && items.get(0).mediaId.startsWith("t:")) {
                loadLib();
                String d = trackDir.get(items.get(0).mediaId);
                ArrayList<MediaItem> l = d == null ? null : lib.get(d);
                if (l != null) {
                    int at = 0;
                    for (int i = 0; i < l.size(); i++) if (l.get(i).mediaId.equals(items.get(0).mediaId)) { at = i; break; }
                    try { player.setWakeMode(C.WAKE_MODE_LOCAL); player.setRepeatMode(Player.REPEAT_MODE_ALL); } catch (Exception e) { }
                    return Futures.immediateFuture(new MediaSession.MediaItemsWithStartPosition(new ArrayList<>(l), at, 0));
                }
            }
            if (!items.isEmpty() && items.get(0).mediaId.startsWith("s:")) try { player.setRepeatMode(Player.REPEAT_MODE_OFF); player.setShuffleModeEnabled(false); player.setWakeMode(C.WAKE_MODE_NETWORK); } catch (Exception e) { }
            return MediaLibrarySession.Callback.super.onSetMediaItems(s, c, items, startIndex, startPos);
        }
        @Override
        public ListenableFuture<List<MediaItem>> onAddMediaItems(MediaSession s, MediaSession.ControllerInfo c, List<MediaItem> items) {
            ArrayList<MediaItem> out = new ArrayList<>();
            for (MediaItem m : items) {
                if (m.localConfiguration != null) { out.add(m); continue; }
                // Głosowo w aucie: „puść Metallica w KILL YOUR EARS”
                if ((m.mediaId == null || m.mediaId.isEmpty()) && m.requestMetadata.searchQuery != null) {
                    List<MediaItem> r = search(m.requestMetadata.searchQuery);
                    if (!r.isEmpty()) { if (r.get(0).mediaId.startsWith("s:")) out.add(r.get(0)); else for (MediaItem t : r) if (t.mediaId.startsWith("t:")) out.add(t); }
                    continue;
                }
                MediaItem f = find(m.mediaId);
                if (f != null) out.add(f);
            }
            retries = 0;
            return Futures.immediateFuture(out);
        }
    }
}
