package io.github.cheldanya.testcast.runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Log;

import io.github.cheldanya.testcast.playback.CastPlaybackActivity;
import io.github.cheldanya.testcast.playback.HybridPlaybackEngine;
import io.github.cheldanya.testcast.playback.WebViewPlaybackEngine;

import io.github.cheldanya.testcast.R;
import io.github.cheldanya.testcast.cast.CastDiscovery;
import io.github.cheldanya.testcast.cast.CastMediaController;
import io.github.cheldanya.testcast.cast.CastServer;
import io.github.cheldanya.testcast.cast.CastSessionRouter;
import io.github.cheldanya.testcast.dial.YouTubeDialServer;
import io.github.cheldanya.testcast.playback.Media3PlaybackEngine;
import io.github.cheldanya.testcast.playback.PlaybackEngine;
import androidx.media3.common.util.UnstableApi;

/** Owns playback and independently managed Cast / YouTube DIAL services. */
@UnstableApi
public final class ReceiverService extends Service {
    private static final String TAG = "TestCast/Service";
    public static final String ACTION_START = "io.github.cheldanya.testcast.action.START";
    public static final String ACTION_STOP = "io.github.cheldanya.testcast.action.STOP";
    public static final String ACTION_SET_CAST = "io.github.cheldanya.testcast.action.SET_CAST";
    public static final String ACTION_SET_DIAL = "io.github.cheldanya.testcast.action.SET_DIAL";
    public static final String ACTION_SET_RECEIVERS = "io.github.cheldanya.testcast.action.SET_RECEIVERS";
    public static final String EXTRA_ENABLED = "enabled";

    private static final String CHANNEL_ID = "testcast_runtime";
    private static final int NOTIFICATION_ID = 41;

    private final LocalBinder binder = new LocalBinder();
    private HybridPlaybackEngine playback;
    private CastMediaController mediaController;
    private CastSessionRouter sessionRouter;
    private CastServer castServer;
    private CastDiscovery castDiscovery;
    private YouTubeDialServer youtubeDialServer;
    private ReceiverSettings settings;
    private WifiManager.MulticastLock multicastLock;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver legacyNetworkReceiver;
    private final Handler networkHandler = new Handler(Looper.getMainLooper());
    private volatile String lastNetworkFingerprint = "";
    private final Runnable networkRestart = this::restartEnabledReceivers;

    private boolean runtimeStarted;
    private boolean castRunning;
    private boolean dialRunning;
    private String castError = "";
    private String dialError = "";
    private String runtimeMessage = "Приёмники выключены";

    public final class LocalBinder extends Binder {
        public ReceiverService getService() { return ReceiverService.this; }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        settings = new ReceiverSettings(getApplicationContext());
        DiagnosticFileLogger.getInstance(this).syncWithSettings();
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        lastNetworkFingerprint = currentNetworkFingerprint();
        registerNetworkMonitor();
        Media3PlaybackEngine media3 = new Media3PlaybackEngine(getApplicationContext());
        WebViewPlaybackEngine browser = new WebViewPlaybackEngine(getApplicationContext());
        playback = new HybridPlaybackEngine(media3, browser);
        mediaController = new CastMediaController(playback);
        sessionRouter = new CastSessionRouter(mediaController, this::closeCastPlaybackSurface);
        playback.setListener((state, error) -> {
            CastServer server = castServer;
            if (server != null) server.onPlaybackChanged(state, error);
            else sessionRouter.onPlaybackChanged(state, error);
            refreshRuntimeMessage();
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();

        if (ACTION_STOP.equals(action)) {
            settings.setCastEnabled(false);
            settings.setDialEnabled(false);
            applyConfiguration();
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (ACTION_SET_RECEIVERS.equals(action)) {
            boolean enabled = intent.getBooleanExtra(EXTRA_ENABLED, false);
            settings.setCastEnabled(enabled);
            settings.setDialEnabled(enabled);
        } else if (ACTION_SET_CAST.equals(action)) {
            settings.setCastEnabled(intent.getBooleanExtra(EXTRA_ENABLED, false));
        } else if (ACTION_SET_DIAL.equals(action)) {
            settings.setDialEnabled(intent.getBooleanExtra(EXTRA_ENABLED, false));
        }

        if (settings.isCastEnabled() || settings.isDialEnabled()) enterForeground();
        applyConfiguration();

        if (!runtimeStarted) {
            stopForeground(true);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        stopReceivers();
        DiagnosticFileLogger.getInstance(this).syncWithSettings();
        if (sessionRouter != null) sessionRouter.closeSession();
        networkHandler.removeCallbacks(networkRestart);
        unregisterNetworkMonitor();
        if (playback != null) playback.release();
        super.onDestroy();
    }

    public synchronized boolean isRuntimeStarted() { return runtimeStarted; }
    public synchronized boolean isCastRunning() { return castRunning; }
    public synchronized boolean isDialRunning() { return dialRunning; }
    public boolean isCastEnabled() { return settings.isCastEnabled(); }
    public boolean isDialEnabled() { return settings.isDialEnabled(); }
    public PlaybackEngine getPlaybackEngine() { return playback; }
    public HybridPlaybackEngine getHybridPlaybackEngine() { return playback; }
    public CastMediaController getMediaController() { return mediaController; }
    public CastSessionRouter getSessionRouter() { return sessionRouter; }
    public synchronized String getRuntimeStatus() { return runtimeMessage; }

    private void closeCastPlaybackSurface() {
        networkHandler.post(CastPlaybackActivity::closeCurrentFromReceiver);
    }

    /** Stops playback when the viewer closes the full-screen video surface. */
    public synchronized void stopPlaybackFromUi() {
        // The TV Back/close action must reach the phone before the playback engine
        // is stopped and the last Cast media status can no longer be sampled.
        if (castServer != null) castServer.closePlaybackSessionFromReceiver();
        else if (sessionRouter != null) sessionRouter.closeSession();
        if (playback != null) playback.stop();
        refreshRuntimeMessage();
    }

    /** Enables or disables Cast V2 and YouTube DIAL as one user-facing receiver. */
    public synchronized void setReceiversEnabled(boolean enabled) {
        settings.setCastEnabled(enabled);
        settings.setDialEnabled(enabled);
        if (enabled) enterForeground();
        applyConfiguration();
        if (!runtimeStarted) stopSelf();
    }

    /** Updates Cast only; YouTube DIAL is not restarted or interrupted. */
    public synchronized void setCastEnabled(boolean enabled) {
        settings.setCastEnabled(enabled);
        if (enabled) enterForeground();
        applyConfiguration();
        if (!runtimeStarted) stopSelf();
    }

    /** Updates YouTube DIAL only; Cast is not restarted or interrupted. */
    public synchronized void setDialEnabled(boolean enabled) {
        settings.setDialEnabled(enabled);
        if (enabled) enterForeground();
        applyConfiguration();
        if (!runtimeStarted) stopSelf();
    }

    /** Restarts only receiver listeners; keeps this service and its playback engine alive. */
    public synchronized void restartEnabledReceivers() {
        boolean castEnabled = settings.isCastEnabled();
        boolean dialEnabled = settings.isDialEnabled();
        Log.i(TAG, "Manual receiver restart requested cast=" + castEnabled + " dial=" + dialEnabled);

        // Do not call stopReceivers(): it tears down the whole runtime state and
        // releases the multicast lock. Recreate just the network listeners.
        stopCast();
        stopDial();

        if (castEnabled || dialEnabled) {
            enterForeground();
        }
        if (castEnabled || dialEnabled) acquireMulticastLock();
        if (castEnabled) ensureCastStarted();
        if (dialEnabled) ensureDialStarted();

        runtimeStarted = castRunning || dialRunning;
        if (runtimeStarted) {
            refreshRuntimeMessage();
        } else {
            runtimeMessage = "Оба приёмника выключены";
            releaseMulticastLock();
        }
        Log.i(TAG, "Manual receiver restart complete: " + runtimeMessage.replace("\\n", " | "));
    }

    private void registerNetworkMonitor() {
        if (connectivityManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    updateNetworkFingerprint(networkFingerprint(network));
                }

                @Override public void onLost(Network network) {
                    updateNetworkFingerprint(currentNetworkFingerprint());
                }

                @Override public void onLinkPropertiesChanged(Network network,
                                                              LinkProperties properties) {
                    updateNetworkFingerprint(fingerprint(properties));
                }
            };
            try {
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
            } catch (RuntimeException error) {
                networkCallback = null;
                Log.w(TAG, "Could not register network callback", error);
            }
        } else {
            legacyNetworkReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    updateNetworkFingerprint(currentNetworkFingerprint());
                }
            };
            IntentFilter filter = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(legacyNetworkReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(legacyNetworkReceiver, filter);
            }
        }
    }

    private void unregisterNetworkMonitor() {
        if (networkCallback != null && connectivityManager != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); }
            catch (RuntimeException ignored) { }
            networkCallback = null;
        }
        if (legacyNetworkReceiver != null) {
            try { unregisterReceiver(legacyNetworkReceiver); }
            catch (RuntimeException ignored) { }
            legacyNetworkReceiver = null;
        }
    }

    private String currentNetworkFingerprint() {
        if (connectivityManager == null) return "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Network active = connectivityManager.getActiveNetwork();
            if (active == null) return "disconnected";
            return networkFingerprint(active);
        }
        try {
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi == null || wifi.getConnectionInfo() == null) return "disconnected";
            return "wifi:" + wifi.getConnectionInfo().getIpAddress();
        } catch (RuntimeException error) {
            return "unknown";
        }
    }

    private String networkFingerprint(Network network) {
        if (connectivityManager == null || network == null) return "disconnected";
        return fingerprint(connectivityManager.getLinkProperties(network));
    }

    private static String fingerprint(LinkProperties properties) {
        if (properties == null) return "disconnected";
        return String.valueOf(properties.getInterfaceName()) + "|"
                + properties.getLinkAddresses();
    }

    private void updateNetworkFingerprint(String fingerprint) {
        if (fingerprint == null) fingerprint = "";
        String previous = lastNetworkFingerprint;
        if (previous.equals(fingerprint)) return;
        lastNetworkFingerprint = fingerprint;
        if (!runtimeStarted) return;
        Log.i(TAG, "Network interface changed; receiver rediscovery scheduled: " + fingerprint);
        networkHandler.removeCallbacks(networkRestart);
        networkHandler.postDelayed(networkRestart, 1500L);
    }

    private void enterForeground() {
        startForeground(NOTIFICATION_ID, buildNotification());
    }

    private synchronized void applyConfiguration() {
        boolean wantCast = settings.isCastEnabled();
        boolean wantDial = settings.isDialEnabled();

        // Hold the multicast lock before NSD registration / SSDP startup.
        if (wantCast || wantDial) acquireMulticastLock();

        if (wantCast) ensureCastStarted();
        else stopCast();

        if (wantDial) ensureDialStarted();
        else stopDial();

        runtimeStarted = castRunning || dialRunning;
        if (runtimeStarted) {
            refreshRuntimeMessage();
        } else {
            releaseMulticastLock();
            runtimeMessage = "Оба приёмника выключены";
            stopForeground(true);
        }

        Log.i(TAG, runtimeMessage.replace("\n", " | "));
    }

    private void refreshRuntimeMessage() {
        String dns = castDiscovery != null && castDiscovery.isRegistered()
                ? "объявлен" : castRunning ? "регистрация" : "выключен";
        StringBuilder text = new StringBuilder();
        text.append("Cast · ").append(settings.isCastEnabled()
                ? (castRunning ? "активен" : "ошибка запуска") : "выключен");
        text.append("\nTLS :8009 · DNS-SD ").append(dns);
        if (!castError.isEmpty()) text.append("\nCast: ").append(castError);
        if (castDiscovery != null && !castDiscovery.getLastError().isEmpty()) {
            text.append("\nDNS-SD: ").append(castDiscovery.getLastError());
        }
        text.append("\nYouTube DIAL · ").append(settings.isDialEnabled()
                ? (dialRunning ? "активен" : "ошибка запуска") : "выключен");
        text.append("\nHTTP :8008 · SSDP :1900");
        if (!dialError.isEmpty()) text.append("\nDIAL: ").append(dialError);
        if (playback != null && !playback.getLastError().isEmpty()) {
            text.append("\nPlayback: ").append(abbreviate(playback.getLastError(), 180));
        }
        runtimeMessage = text.toString();
    }

    /**
     * Bring the TV video surface to the foreground when a sender launches an
     * app or issues LOAD. The receiver service continues to own the player.
     */
    private void showCastPlaybackSurface() {
        networkHandler.post(() -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && !Settings.canDrawOverlays(this)) {
                Log.w(TAG, "Overlay permission is not granted; attempting normal "
                        + "foreground playback launch anyway");
            }
            Intent intent = new Intent(this, CastPlaybackActivity.class)
                    // Dedicated taskAffinity on CastPlaybackActivity keeps the sender's
                    // foreground task underneath. CLEAR_TASK removes any stale player UI
                    // without bringing TestCast's dashboard to the foreground on exit.
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            try {
                startActivity(intent);
                Log.i(TAG, "Full-screen Cast playback surface requested");
            } catch (RuntimeException error) {
                Log.e(TAG, "Could not bring Cast playback surface to foreground", error);
            }
        });
    }

    private void ensureCastStarted() {
        if (castRunning) return;
        try {
            castServer = new CastServer(this, sessionRouter,
                    settings.getDeviceName(), settings.getDeviceId(),
                    this::showCastPlaybackSurface);
            castServer.start();

            castDiscovery = new CastDiscovery(this,
                    settings.getDeviceName(), settings.getDeviceId());
            castDiscovery.start();

            castRunning = true;
            castError = "";
        } catch (Exception error) {
            castError = error.getClass().getSimpleName() + ": " + safeMessage(error);
            Log.e(TAG, "Cast receiver failed to start", error);
            stopCast();
        }
    }

    private void ensureDialStarted() {
        if (dialRunning) return;
        try {
            youtubeDialServer = new YouTubeDialServer(this,
                    settings.getDeviceName(), settings.getDeviceId());
            youtubeDialServer.start();
            dialRunning = true;
            dialError = "";
        } catch (Exception error) {
            dialError = error.getClass().getSimpleName() + ": " + safeMessage(error);
            Log.e(TAG, "YouTube DIAL failed to start", error);
            stopDial();
        }
    }

    private void stopCast() {
        if (castDiscovery != null) castDiscovery.stop();
        if (castServer != null) castServer.stop();
        castDiscovery = null;
        castServer = null;
        castRunning = false;
    }

    private void stopDial() {
        if (youtubeDialServer != null) youtubeDialServer.stop();
        youtubeDialServer = null;
        dialRunning = false;
    }

    private synchronized void stopReceivers() {
        stopCast();
        stopDial();
        runtimeStarted = false;
        releaseMulticastLock();
        runtimeMessage = "Приёмники выключены";
    }

    private void acquireMulticastLock() {
        if (multicastLock != null && multicastLock.isHeld()) return;
        try {
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            multicastLock = wifi.createMulticastLock("TestCast:discovery");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not acquire Wi-Fi multicast lock", error);
        }
    }

    private void releaseMulticastLock() {
        if (multicastLock != null && multicastLock.isHeld()) {
            try { multicastLock.release(); } catch (RuntimeException ignored) { }
        }
        multicastLock = null;
    }

    private static String safeMessage(Throwable error) {
        String value = error.getMessage();
        return value == null ? "unknown error" : value;
    }

    private static String abbreviate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) return value;
        return value.substring(0, maxLength - 1) + "…";
    }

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
                CHANNEL_ID, "TestCast receiver", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Cast and YouTube DIAL receivers");
        manager.createNotificationChannel(channel);
    }
}