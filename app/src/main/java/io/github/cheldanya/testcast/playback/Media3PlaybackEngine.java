package io.github.cheldanya.testcast.playback;

import android.content.Context;
import android.net.Uri;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.C;
import androidx.media3.exoplayer.ExoPlayer;

/** Media3 implementation of the protocol-neutral playback contract. */
public final class Media3PlaybackEngine implements PlaybackEngine {
    private final ExoPlayer player;
    private Listener listener;
    private float volume = 1.0f;
    private boolean muted;
    private State lastState = State.IDLE;

    public Media3PlaybackEngine(Context context) {
        player = new ExoPlayer.Builder(context.getApplicationContext()).build();
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                publishState(null);
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                publishState(null);
            }

            @Override
            public void onPlayerError(androidx.media3.common.PlaybackException error) {
                publishState(error.getMessage());
            }
        });
    }

    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
        publishState(null);
    }

    @Override
    public void load(String url, String mimeType, long startPositionMs, boolean autoplay) {
        if (url == null || url.trim().isEmpty()) {
            throw new IllegalArgumentException("Media URL is empty");
        }
        MediaItem.Builder item = new MediaItem.Builder().setUri(Uri.parse(url.trim()));
        if (mimeType != null && !mimeType.trim().isEmpty()) {
            item.setMimeType(mimeType.trim());
        }
        player.setMediaItem(item.build(), Math.max(0L, startPositionMs));
        player.setPlayWhenReady(autoplay);
        player.prepare();
    }

    @Override public void play() { player.play(); }
    @Override public void pause() { player.pause(); }

    @Override
    public void stop() {
        player.stop();
        player.clearMediaItems();
        publishState(null);
    }

    @Override public void seekTo(long positionMs) { player.seekTo(Math.max(0L, positionMs)); }

    @Override
    public void setVolume(float volume) {
        this.volume = clamp(volume, 0.0f, 1.0f);
        applyVolume();
    }

    @Override
    public void setMuted(boolean muted) {
        this.muted = muted;
        applyVolume();
    }

    @Override
    public void setPlaybackRate(float rate) {
        player.setPlaybackParameters(new PlaybackParameters(clamp(rate, 0.25f, 4.0f)));
    }

    @Override public long getPositionMs() { return Math.max(0L, player.getCurrentPosition()); }

    @Override
    public long getDurationMs() {
        long duration = player.getDuration();
        return duration == C.TIME_UNSET ? -1L : Math.max(0L, duration);
    }

    @Override public boolean isPlaying() { return player.isPlaying(); }
    @Override public State getState() { return mapState(player.getPlaybackState(), player.getPlayerError() != null); }

    @Override
    public int getSupportedCommands() {
        // Track editing is intentionally not advertised until the Media3 track mapper is wired.
        return COMMAND_PLAY_PAUSE | COMMAND_SEEK | COMMAND_SET_VOLUME | COMMAND_SET_MUTED | COMMAND_SET_RATE;
    }

    @Override public void release() { player.release(); }

    private void applyVolume() {
        player.setVolume(muted ? 0.0f : volume);
    }

    private void publishState(String error) {
        State next = mapState(player.getPlaybackState(), error != null || player.getPlayerError() != null);
        if (next != lastState || error != null) {
            lastState = next;
            Listener current = listener;
            if (current != null) current.onStateChanged(next, error);
        }
    }

    private static State mapState(int playbackState, boolean hasError) {
        if (hasError) return State.ERROR;
        if (playbackState == Player.STATE_BUFFERING) return State.BUFFERING;
        if (playbackState == Player.STATE_READY) return State.READY;
        if (playbackState == Player.STATE_ENDED) return State.ENDED;
        return State.IDLE;
    }

    private static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
