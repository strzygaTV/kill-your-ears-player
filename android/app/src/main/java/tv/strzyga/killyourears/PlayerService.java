package tv.strzyga.killyourears;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;

/** Mały player w pasku powiadomień i na ekranie blokady; trzyma też muzykę przy życiu w tle. */
public class PlayerService extends Service {
    static PlayerService inst;
    static MainActivity act;
    static String title = "", sub = "";
    static boolean playing = false;
    private MediaSession ms;
    private static final String CH = "player";

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        inst = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CH, "Odtwarzacz", NotificationManager.IMPORTANCE_LOW);
            c.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(c);
        }
        ms = new MediaSession(this, "KillYourEars");
        ms.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { cmd("toggle"); }
            @Override public void onPause() { cmd("toggle"); }
            @Override public void onSkipToNext() { cmd("next"); }
            @Override public void onSkipToPrevious() { cmd("prev"); }
            @Override public void onStop() { cmd("stop"); }
        });
        ms.setActive(true);
    }

    static void cmd(String c) {
        MainActivity a = act;
        if (a != null) a.runOnUiThread(() -> { if (a.web != null) a.web.evaluateJavascript("window.__kyeCmd&&window.__kyeCmd('" + c + "')", null); });
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String a = i != null ? i.getAction() : null;
        if ("kye.close".equals(a)) { cmd("stop"); playing = false; stopForeground(true); stopSelf(); return START_NOT_STICKY; }
        if (a != null && a.startsWith("kye.")) cmd(a.substring(4));
        update();
        return START_NOT_STICKY;
    }

    private PendingIntent pi(String c, int code) {
        return PendingIntent.getService(this, code, new Intent(this, PlayerService.class).setAction("kye." + c), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification.Action act(int icon, String label, String c, int code) {
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi(c, code)).build();
    }

    void update() {
        ms.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title).putString(MediaMetadata.METADATA_KEY_ARTIST, sub).build());
        ms.setPlaybackState(new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP)
            .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build());
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        b.setSmallIcon(R.drawable.ic_note)
            .setLargeIcon(BitmapFactory.decodeResource(getResources(), R.mipmap.ic_launcher))
            .setContentTitle(title).setContentText(sub)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
            .setOngoing(playing).setShowWhen(false).setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(act(android.R.drawable.ic_media_previous, "Poprzedni", "prev", 1))
            .addAction(playing ? act(android.R.drawable.ic_media_pause, "Pauza", "toggle", 2) : act(android.R.drawable.ic_media_play, "Graj", "toggle", 2))
            .addAction(act(android.R.drawable.ic_media_next, "Następny", "next", 3))
            .addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "Zamknij", "close", 4))
            .setStyle(new Notification.MediaStyle().setMediaSession(ms.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(1, n);
        } catch (Exception e) {
            try { getSystemService(NotificationManager.class).notify(1, n); } catch (Exception x) { }
        }
    }

    @Override public void onDestroy() { inst = null; if (ms != null) ms.release(); super.onDestroy(); }
}
