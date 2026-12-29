package com.antigravity.novaplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.session.MediaSession;
import android.os.Build;
import android.os.IBinder;

public class MediaPlaybackService extends Service {
    public static final String CHANNEL_ID = "novaplay_playback_channel";
    public static final int NOTIF_ID = 4101;
    public static final String ACTION_UPDATE = "com.antigravity.novaplay.ACTION_UPDATE";
    public static final String ACTION_TOGGLE = "com.antigravity.novaplay.ACTION_TOGGLE";
    public static final String ACTION_STOP = "com.antigravity.novaplay.ACTION_STOP";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_SUBTITLE = "subtitle";
    public static final String EXTRA_PLAYING = "playing";
    public static final String EXTRA_TOKEN = "token";

    public interface ControlListener {
        void onNotifToggle();
        void onNotifStop();
    }

    private static volatile ControlListener controlListener;

    public static void setControlListener(ControlListener listener) {
        controlListener = listener;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(getString(R.string.notif_channel_desc));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        if (ACTION_TOGGLE.equals(action)) {
            ControlListener cl = controlListener;
            if (cl != null) cl.onNotifToggle();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            ControlListener cl = controlListener;
            if (cl != null) cl.onNotifStop();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_UPDATE.equals(action)) {
            String title = intent.getStringExtra(EXTRA_TITLE);
            String subtitle = intent.getStringExtra(EXTRA_SUBTITLE);
            boolean playing = intent.getBooleanExtra(EXTRA_PLAYING, false);
            MediaSession.Token token = getTokenExtra(intent);
            Notification n = buildNotification(
                    title != null && !title.isEmpty() ? title : getString(R.string.app_name),
                    subtitle != null ? subtitle : "",
                    playing,
                    token);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIF_ID, n);
                }
            } catch (RuntimeException ignored) {
                // Android 12+ may reject FGS start if app is restricted; degrade gracefully
            }
        }
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private MediaSession.Token getTokenExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(EXTRA_TOKEN, MediaSession.Token.class);
        }
        return intent.getParcelableExtra(EXTRA_TOKEN);
    }

    private Notification buildNotification(String title, String subtitle, boolean playing, MediaSession.Token token) {
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Intent toggleIntent = new Intent(this, MediaPlaybackService.class).setAction(ACTION_TOGGLE);
        PendingIntent togglePi = PendingIntent.getService(this, 1, toggleIntent, piFlags);

        Intent stopIntent = new Intent(this, MediaPlaybackService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stopIntent, piFlags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = buildLegacyBuilder();
        }

        Notification.Action toggleAction = new Notification.Action.Builder(
                Icon.createWithResource(this, playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
                getString(playing ? R.string.notif_action_pause : R.string.notif_action_play),
                togglePi).build();

        Notification.Action stopAction = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                getString(R.string.notif_action_stop),
                stopPi).build();

        Notification.MediaStyle style = new Notification.MediaStyle()
                .setShowActionsInCompactView(0, 1);
        if (token != null) {
            style.setMediaSession(token);
        }

        return b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(subtitle.isEmpty() ? getString(playing ? R.string.notif_playing : R.string.notif_paused) : subtitle)
                .setContentIntent(contentPi)
                .setOngoing(playing)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(toggleAction)
                .addAction(stopAction)
                .setStyle(style)
                .build();
    }

    @SuppressWarnings("deprecation")
    private Notification.Builder buildLegacyBuilder() {
        return new Notification.Builder(this);
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void onDestroy() {
        stopForegroundCompat();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
