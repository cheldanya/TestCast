package io.github.cheldanya.testcast.playback;

import java.util.Map;

/** Protocol-neutral playback surface used by receiver adapters. */
public interface PlaybackEngine {
    int COMMAND_PLAY_PAUSE = 1;
    int COMMAND_SEEK = 1 << 1;
    int COMMAND_SET_VOLUME = 1 << 2;
    int COMMAND_SET_MUTED = 1 << 3;
    int COMMAND_SET_RATE = 1 << 13;

    enum State {
        IDLE,
        BUFFERING,
        READY,
        PAUSED,
        ENDED,
        ERROR
    }

    interface Listener {
        void onStateChanged(State state, String errorMessage);
    }

    void setListener(Listener listener);
    void load(String url, String mimeType, long startPositionMs, boolean autoplay);
    /** Optional HTTP request headers supplied by the Cast sender's media customData. */
    default void load(String url, String mimeType, long startPositionMs, boolean autoplay,
                      Map<String, String> requestHeaders) {
        load(url, mimeType, startPositionMs, autoplay);
    }
    /** Optional source-page fallback and origin for sender cookies. */
    default void load(String url, String mimeType, long startPositionMs, boolean autoplay,
                      Map<String, String> requestHeaders, String fallbackPageUrl,
                      String cookieScopeUrl) {
        load(url, mimeType, startPositionMs, autoplay, requestHeaders);
    }
    void play();
    void pause();
    void stop();
    void seekTo(long positionMs);
    void setVolume(float volume);
    void setMuted(boolean muted);
    void setPlaybackRate(float rate);
    long getPositionMs();
    long getDurationMs();
    boolean isPlaying();
    State getState();
    int getSupportedCommands();
    void release();
}
