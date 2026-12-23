package io.github.cheldanya.testcast.runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

import io.github.cheldanya.testcast.R;
import io.github.cheldanya.testcast.cast.CastMediaController;
import io.github.cheldanya.testcast.cast.CastSessionRouter;
import io.github.cheldanya.testcast.playback.Media3PlaybackEngine;
import io.github.cheldanya.testcast.playback.PlaybackEngine;

/** Owns playback and receiver-session state for the lifetime of the runtime. */
public final class ReceiverService extends Service {
    public static final String ACTION_START = "io.github.cheldanya.testcast.action.START";
    public static final String ACTION_STOP = "io.github.cheldanya.testcast.action.STOP";
    private static final String CHANNEL_ID = "testcast_runtime";
    private static final int NOTIFICATION_ID = 41;

    private final LocalBinder binder = new LocalBinder();
    private Media3PlaybackEngine playback;
    private CastMediaController mediaController;
    private CastSessionRouter sessionRouter;
    private boolean runtimeStarted;

    public final class LocalBinder extends Binder {
        public ReceiverService getService() { return ReceiverService.this; }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        playback = new Media3PlaybackEngine(getApplicationContext());
        mediaController = new CastMediaController(playback);
        sessionRouter = new CastSessionRouter(mediaController);
        playback.setListener((state, error) -> sessionRouter.onPlaybackChanged(state, error));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            runtimeStarted = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION_ID, buildNotification());
        runtimeStarted = true;
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        runtimeStarted = false;
        if (sessionRouter != null) sessionRouter.closeSession();
        if (playback != null) playback.release();
        super.onDestroy();
    }

    public boolean isRuntimeStarted() { return runtimeStarted; }
    public PlaybackEngine getPlaybackEngine() { return playback; }
    public CastMediaController getMediaController() { return mediaController; }
    public CastSessionRouter getSessionRouter() { return sessionRouter; }

    private Notification buildNotification() {
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_text))
                .setOngoing(true)
                .build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "TestCast runtime", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Persistent media receiver runtime");
        manager.createNotificationChannel(channel);
    }
}
