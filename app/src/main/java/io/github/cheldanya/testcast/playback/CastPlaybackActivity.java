package io.github.cheldanya.testcast.playback;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.graphics.Color;
import android.view.View;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;

import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.ui.PlayerView;

import io.github.cheldanya.testcast.runtime.ReceiverService;

/** Full-screen Cast playback surface; the foreground service owns the player. */
@UnstableApi
public final class CastPlaybackActivity extends ComponentActivity {
    private static volatile CastPlaybackActivity current;
    private PlayerView playerView;
    private FrameLayout rootView;
    private WebView browserView;
    private View browserFullscreenView;
    private WebChromeClient.CustomViewCallback browserFullscreenCallback;
    private HybridPlaybackEngine hybridPlayback;
    private ReceiverService receiverService;
    private Player attachedPlayer;
    private boolean bound;
    private final Handler watchdog = new Handler(Looper.getMainLooper());
    private boolean playbackAttemptStarted;
    private boolean closeRequested;
    private long bufferingSinceMs;
    private long lastProgressAtMs;
    private long lastPositionMs;
    private static final long BUFFERING_LIMIT_MS = 40_000L;
    private static final long STALL_LIMIT_MS = 45_000L;

    private final Runnable playbackWatchdog = new Runnable() {
        @Override public void run() {
            Player player = attachedPlayer;
            if (player == null || closeRequested || isFinishing()) return;
            long now = SystemClock.elapsedRealtime();
            int state = player.getPlaybackState();
            if (state == Player.STATE_BUFFERING) {
                if (bufferingSinceMs == 0L) bufferingSinceMs = now;
                if (now - bufferingSinceMs >= BUFFERING_LIMIT_MS) {
                    Log.w("TestCast/Playback", "Closing stalled Cast surface: buffering timeout");
                    closePlaybackTask();
                    return;
                }
            } else {
                bufferingSinceMs = 0L;
            }

            if (state == Player.STATE_READY && player.getPlayWhenReady()) {
                long position = player.getCurrentPosition();
                if (position > lastPositionMs + 250L) {
                    lastPositionMs = position;
                    lastProgressAtMs = now;
                } else if (lastProgressAtMs == 0L) {
                    lastProgressAtMs = now;
                } else if (now - lastProgressAtMs >= STALL_LIMIT_MS) {
                    Log.w("TestCast/Playback", "Closing stalled Cast surface: playback position stopped");
                    closePlaybackTask();
                    return;
                }
            } else {
                lastProgressAtMs = 0L;
                if (state == Player.STATE_IDLE && playbackAttemptStarted) {
                    Log.i("TestCast/Playback", "Closing Cast surface after player returned to IDLE");
                    closePlaybackTask();
                    return;
                }
            }
            watchdog.postDelayed(this, 5_000L);
        }
    };

    private final Player.Listener playbackListener = new Player.Listener() {
        @Override public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_BUFFERING || state == Player.STATE_READY) {
                playbackAttemptStarted = true;
            }
            if (state == Player.STATE_ENDED) closePlaybackTask();
            else if (state == Player.STATE_IDLE && playbackAttemptStarted) closePlaybackTask();
            else if (state == Player.STATE_BUFFERING) {
                bufferingSinceMs = SystemClock.elapsedRealtime();
            } else if (state == Player.STATE_READY) {
                bufferingSinceMs = 0L;
                lastPositionMs = attachedPlayer == null ? 0L : attachedPlayer.getCurrentPosition();
                lastProgressAtMs = SystemClock.elapsedRealtime();
            }
        }

        @Override public void onPlayerError(androidx.media3.common.PlaybackException error) {
            Log.e("TestCast/Playback", "Closing Cast surface after player error", error);
            closePlaybackTask();
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            receiverService = ((ReceiverService.LocalBinder) binder).getService();
            bound = true;
            hybridPlayback = receiverService.getHybridPlaybackEngine();
            hybridPlayback.setBackendListener(backend ->
                    runOnUiThread(() -> applyPlaybackBackend(backend)));
            applyPlaybackBackend(hybridPlayback.getActiveBackend());
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            if (hybridPlayback != null) hybridPlayback.setBackendListener(null);
            detachPlayer();
            detachBrowser();
            hybridPlayback = null;
            receiverService = null;
            bound = false;
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (browserFullscreenView != null) hideBrowserFullscreen();
                else closePlaybackTask();
            }
        });
        current = this;
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        window.setBackgroundDrawableResource(android.R.color.black);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        rootView = new FrameLayout(this);
        rootView.setBackgroundColor(Color.BLACK);
        playerView = (PlayerView) getLayoutInflater().inflate(
                io.github.cheldanya.testcast.R.layout.cast_playback_player_view, rootView, false);
        playerView.setUseController(true);
        playerView.setControllerAutoShow(true);
        playerView.setControllerHideOnTouch(true);
        playerView.setControllerShowTimeoutMs(1500);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        playerView.setShutterBackgroundColor(Color.BLACK);
        playerView.setFocusable(true);
        playerView.setFocusableInTouchMode(true);
        playerView.setContentDescription("Cast video player");
        rootView.addView(playerView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        android.view.View qualityButton = playerView.findViewById(
                io.github.cheldanya.testcast.R.id.exo_quality);
        if (qualityButton != null) {
            qualityButton.setOnClickListener(v -> showQualityDialog());
        } else {
            Log.e("TestCast/Playback", "Embedded quality button missing from Media3 controller");
        }
        setContentView(rootView);
        playerView.requestFocus();
    }

    @Override protected void onStart() {
        super.onStart();
        bound = bindService(new Intent(this, ReceiverService.class), connection, Context.BIND_AUTO_CREATE);
        watchdog.removeCallbacks(playbackWatchdog);
        watchdog.postDelayed(playbackWatchdog, 5_000L);
    }

    @Override protected void onStop() {
        watchdog.removeCallbacks(playbackWatchdog);
        if (hybridPlayback != null) hybridPlayback.setBackendListener(null);
        detachPlayer();
        detachBrowser();
        if(bound){unbindService(connection);bound=false;receiverService=null;hybridPlayback=null;}
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        if (browserView != null) browserView.onResume();
        if ((browserView == null || browserView.getVisibility() != View.VISIBLE)
                && browserFullscreenView == null && playerView != null) {
            playerView.requestFocus();
        }
    }

    @Override protected void onPause() {
        if (browserView != null) browserView.onPause();
        super.onPause();
    }

    /** Called by the receiver when the phone ends or drops the Cast session. */
    public static void closeCurrentFromReceiver() {
        CastPlaybackActivity activity = current;
        if (activity != null) activity.closePlaybackTask();
    }

    /**
     * The playback surface runs in its own task. Removing that task restores
     * whichever application was in front before the Cast session started.
     */
    private void closePlaybackTask() {
        runOnUiThread(() -> {
            if (!isFinishing() && !closeRequested) {
                closeRequested = true;
                watchdog.removeCallbacks(playbackWatchdog);
                if (receiverService != null) {
                    receiverService.stopPlaybackFromUi();
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    finishAndRemoveTask();
                } else {
                    finish();
                }
            }
        });
    }


    private static final class QualityChoice {
        final Tracks.Group group;
        final int trackIndex;
        final Format format;

        QualityChoice(Tracks.Group group, int trackIndex, Format format) {
            this.group = group;
            this.trackIndex = trackIndex;
            this.format = format;
        }

        String label() {
            StringBuilder label = new StringBuilder();
            if (format.height > 0) label.append(format.height).append("p");
            else if (format.width > 0) label.append(format.width).append(" px");
            else label.append("Видео");
            if (format.bitrate > 0) {
                label.append(" · ").append(String.format(java.util.Locale.US, "%.1f Мбит/с",
                        format.bitrate / 1_000_000.0));
            }
            return label.toString();
        }
    }

    /** Applies a real Media3 track-selection override; Auto restores adaptive selection. */
    private void showQualityDialog() {
        if (attachedPlayer == null) {
            new AlertDialog.Builder(this).setTitle("Качество видео")
                    .setMessage("Плеер ещё не подключён.")
                    .setPositiveButton("ОК", null).show();
            return;
        }

        List<QualityChoice> choices = new ArrayList<>();
        for (Tracks.Group group : attachedPlayer.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i)) continue;
                choices.add(new QualityChoice(group, i, group.getTrackFormat(i)));
            }
        }
        Collections.sort(choices, (a, b) -> {
            int byHeight = Integer.compare(b.format.height, a.format.height);
            if (byHeight != 0) return byHeight;
            return Integer.compare(b.format.bitrate, a.format.bitrate);
        });

        List<String> labels = new ArrayList<>();
        labels.add("Автоматически");
        for (QualityChoice choice : choices) labels.add(choice.label());
        if (choices.isEmpty()) labels.add("Источник не предоставляет варианты качества");

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Качество видео")
                .setItems(labels.toArray(new CharSequence[0]), (shown, which) -> {
                    Player player = attachedPlayer;
                    if (player == null) return;
                    androidx.media3.common.TrackSelectionParameters.Builder parameters =
                            player.getTrackSelectionParameters().buildUpon();
                    if (which == 0) {
                        parameters.clearOverridesOfType(C.TRACK_TYPE_VIDEO);
                        Log.i("TestCast/Playback", "Video quality set to automatic");
                    } else if (which - 1 < choices.size()) {
                        QualityChoice choice = choices.get(which - 1);
                        parameters.setOverrideForType(new TrackSelectionOverride(
                                choice.group.getMediaTrackGroup(), choice.trackIndex));
                        Log.i("TestCast/Playback", "Video quality selected: " + choice.label());
                    } else {
                        return;
                    }
                    player.setTrackSelectionParameters(parameters.build());
                })
                .setNegativeButton("ЗАКРЫТЬ", null)
                .create();
        dialog.show();
    }


    private void applyPlaybackBackend(PlaybackEngine backend) {
        if (receiverService == null || rootView == null || playerView == null || isFinishing()) return;
        if (backend instanceof Media3PlaybackEngine) {
            detachBrowser();
            playerView.setVisibility(View.VISIBLE);
            Player player = ((Media3PlaybackEngine) backend).getPlayer();
            if (attachedPlayer != player) {
                if (attachedPlayer != null) attachedPlayer.removeListener(playbackListener);
                attachedPlayer = player;
                attachedPlayer.addListener(playbackListener);
            }
            playerView.setPlayer(player);
            playerView.requestFocus();
            if (player.getPlaybackState() == Player.STATE_BUFFERING
                    || player.getPlaybackState() == Player.STATE_READY) {
                playbackAttemptStarted = true;
            }
            if (player.getPlaybackState() == Player.STATE_ENDED
                    || player.getPlayerError() != null) closePlaybackTask();
            else watchdog.removeCallbacks(playbackWatchdog);
            watchdog.postDelayed(playbackWatchdog, 5_000L);
            return;
        }

        if (backend instanceof WebViewPlaybackEngine) {
            detachPlayer();
            playerView.setVisibility(View.GONE);
            ensureBrowserView();
            browserView.setVisibility(View.VISIBLE);
            ((WebViewPlaybackEngine) backend).attach(browserView, createBrowserChromeClient());
            browserView.requestFocus();
            watchdog.removeCallbacks(playbackWatchdog);
        }
    }

    private void ensureBrowserView() {
        if (browserView != null || rootView == null) return;
        browserView = new WebView(this);
        browserView.setVisibility(View.GONE);
        browserView.setFocusable(true);
        browserView.setFocusableInTouchMode(true);
        rootView.addView(browserView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
    }

    private WebChromeClient createBrowserChromeClient() {
        return new WebChromeClient() {
            @Override public void onShowCustomView(View view, CustomViewCallback callback) {
                if (browserFullscreenView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                browserFullscreenView = view;
                browserFullscreenCallback = callback;
                if (browserView != null) browserView.setVisibility(View.GONE);
                playerView.setVisibility(View.GONE);
                rootView.addView(view, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
                view.requestFocus();
            }

            @Override public void onHideCustomView() {
                hideBrowserFullscreen();
            }

            @Override public void onPermissionRequest(android.webkit.PermissionRequest request) {
                // Remote pages do not receive camera, microphone, geolocation or DRM-ID grants.
                request.deny();
            }
        };
    }

    private void hideBrowserFullscreen() {
        if (browserFullscreenView != null) {
            rootView.removeView(browserFullscreenView);
            browserFullscreenView = null;
        }
        WebChromeClient.CustomViewCallback callback = browserFullscreenCallback;
        browserFullscreenCallback = null;
        if (callback != null) callback.onCustomViewHidden();
        if (browserView != null && hybridPlayback != null
                && hybridPlayback.getActiveBackend() instanceof WebViewPlaybackEngine) {
            browserView.setVisibility(View.VISIBLE);
            browserView.requestFocus();
        } else if (playerView != null) {
            playerView.setVisibility(View.VISIBLE);
            playerView.requestFocus();
        }
    }

    private void detachBrowser() {
        if (browserFullscreenView != null) hideBrowserFullscreen();
        if (browserView != null) {
            WebViewPlaybackEngine browserBackend = hybridPlayback == null
                    ? null : hybridPlayback.getBrowserBackend();
            if (browserBackend != null) browserBackend.detach(browserView);
            browserView.setVisibility(View.GONE);
        }
    }

    private void detachPlayer() {
        watchdog.removeCallbacks(playbackWatchdog);
        if(attachedPlayer!=null){attachedPlayer.removeListener(playbackListener);attachedPlayer=null;}
        if(playerView!=null)playerView.setPlayer(null);
    }

    @Override protected void onDestroy() {
        if (hybridPlayback != null) hybridPlayback.setBackendListener(null);
        detachPlayer();
        detachBrowser();
        if (browserView != null) {
            browserView.stopLoading();
            browserView.loadUrl("about:blank");
            browserView.removeAllViews();
            browserView.destroy();
            browserView = null;
        }
        if (current == this) current = null;
        watchdog.removeCallbacks(playbackWatchdog);
        super.onDestroy();
    }
}
