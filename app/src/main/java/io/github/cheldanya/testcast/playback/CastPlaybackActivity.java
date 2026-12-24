package io.github.cheldanya.testcast.playback;

import android.app.Activity;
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

import androidx.media3.common.Player;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import io.github.cheldanya.testcast.runtime.ReceiverService;

/** Full-screen Cast playback surface; the foreground service owns the player. */
public final class CastPlaybackActivity extends Activity {
    private PlayerView playerView;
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
            attachPlayer();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            detachPlayer();
            receiverService = null;
            bound = false;
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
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
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        playerView = new PlayerView(this);
        playerView.setUseController(true);
        playerView.setControllerAutoShow(true);
        playerView.setControllerHideOnTouch(true);
        playerView.setControllerShowTimeoutMs(1500);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        playerView.setShutterBackgroundColor(Color.BLACK);
        playerView.setFocusable(true);
        playerView.setFocusableInTouchMode(true);
        playerView.setContentDescription("Cast video player");
        root.addView(playerView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,FrameLayout.LayoutParams.MATCH_PARENT,Gravity.CENTER));
        setContentView(root);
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
        detachPlayer();
        if(bound){unbindService(connection);bound=false;receiverService=null;}
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        if(playerView!=null)playerView.requestFocus();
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    finishAndRemoveTask();
                } else {
                    finish();
                }
            }
        });
    }

    private void attachPlayer() {
        if(receiverService==null||playerView==null)return;
        if(receiverService.getPlaybackEngine() instanceof Media3PlaybackEngine){
            Player player=((Media3PlaybackEngine)receiverService.getPlaybackEngine()).getPlayer();
            if(attachedPlayer!=player){
                if(attachedPlayer!=null)attachedPlayer.removeListener(playbackListener);
                attachedPlayer=player;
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
        }
    }

    private void detachPlayer() {
        watchdog.removeCallbacks(playbackWatchdog);
        if(attachedPlayer!=null){attachedPlayer.removeListener(playbackListener);attachedPlayer=null;}
        if(playerView!=null)playerView.setPlayer(null);
    }
}
