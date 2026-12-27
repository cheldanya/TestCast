package io.github.cheldanya.testcast.playback;

import io.github.cheldanya.testcast.cast.MediaUrl;

import java.util.Collections;
import java.util.Map;
import androidx.media3.common.util.UnstableApi;

/**
 * Selects Media3 for direct media and WebView for HTML receiver pages.
 * The two backends share one Cast-facing playback contract.
 */
@UnstableApi
public final class HybridPlaybackEngine implements PlaybackEngine {
    public interface BackendListener {
        void onBackendChanged(PlaybackEngine backend);
    }

    private final PlaybackEngine media3;
    private final PlaybackEngine browser;
    private volatile PlaybackEngine active;
    private volatile Listener listener;
    private volatile BackendListener backendListener;
    private float volume = 1.0f;
    private boolean muted;
    private float playbackRate = 1.0f;
    private volatile Map<String, String> requestHeaders = Collections.emptyMap();
    private volatile String lastRequestedUrl = "";
    private volatile String lastMimeType = "";
    private volatile String fallbackPageUrl = "";
    private volatile String cookieScopeUrl = "";
    private volatile long lastStartPositionMs;
    private volatile boolean lastAutoplay = true;
    private volatile boolean browserFallbackAttempted;

    public HybridPlaybackEngine(PlaybackEngine media3, PlaybackEngine browser) {
        if (media3 == null || browser == null) {
            throw new IllegalArgumentException("Both playback backends are required");
        }
        this.media3 = media3;
        this.browser = browser;
        this.active = media3;
        this.media3.setListener((state, error) -> forward(media3, state, error));
        this.browser.setListener((state, error) -> forward(browser, state, error));
        if (media3 instanceof Media3PlaybackEngine) {
            ((Media3PlaybackEngine) media3).setHtmlFallbackListener(this::loadBrowserFallback);
        }
    }

    private void forward(PlaybackEngine source, State state, String error) {
        if (source == media3 && state == State.ERROR && active == media3
                && !browserFallbackAttempted && isHttpUrl(lastRequestedUrl)) {
            browserFallbackAttempted = true;
            loadBrowserFallback(lastRequestedUrl, lastStartPositionMs, lastAutoplay);
            return;
        }
        Listener current = listener;
        if (source == active && current != null) current.onStateChanged(state, error);
    }

    private static boolean isHttpUrl(String value) {
        if (value == null) return false;
        String normalized = value.trim().toLowerCase(java.util.Locale.US);
        return normalized.startsWith("http://") || normalized.startsWith("https://");
    }

    public PlaybackEngine getActiveBackend() { return active; }

    /** Returns the Activity-hosted browser implementation, or null for a test/fallback backend. */
    public WebViewPlaybackEngine getBrowserBackend() {
        return browser instanceof WebViewPlaybackEngine
                ? (WebViewPlaybackEngine) browser : null;
    }

    public void setBackendListener(BackendListener listener) {
        backendListener = listener;
    }

    private void activate(PlaybackEngine target) {
        PlaybackEngine previous = active;
        if (previous == target) return;
        active = target;
        if (previous != null) previous.stop();
        BackendListener current = backendListener;
        if (current != null) current.onBackendChanged(target);
        target.setVolume(volume);
        target.setMuted(muted);
        target.setPlaybackRate(playbackRate);
    }

    private void loadBrowserFallback(String url, long startPositionMs, boolean autoplay) {
        if (active != media3) return;
        String page = isHttpUrl(fallbackPageUrl) ? fallbackPageUrl : url;
        String cookieScope = isHttpUrl(cookieScopeUrl) ? cookieScopeUrl : url;
        activate(browser);
        browser.load(page, "text/html", startPositionMs, autoplay,
                requestHeaders, "", cookieScope);
    }

    @Override public void setListener(Listener listener) {
        this.listener = listener;
        if (listener != null) {
            PlaybackEngine current = active;
            String error = current instanceof Media3PlaybackEngine
                    ? ((Media3PlaybackEngine) current).getLastError()
                    : current instanceof WebViewPlaybackEngine
                            ? ((WebViewPlaybackEngine) current).getLastError() : null;
            listener.onStateChanged(current.getState(), error);
        }
    }

    @Override public void load(String url, String mimeType, long startPositionMs, boolean autoplay) {
        load(url, mimeType, startPositionMs, autoplay, Collections.emptyMap(), "", url);
    }

    @Override public void load(String url, String mimeType, long startPositionMs, boolean autoplay,
                               Map<String, String> requestHeaders) {
        load(url, mimeType, startPositionMs, autoplay, requestHeaders, "", url);
    }

    @Override public void load(String url, String mimeType, long startPositionMs, boolean autoplay,
                               Map<String, String> requestHeaders, String fallbackPageUrl,
                               String cookieScopeUrl) {
        this.requestHeaders = requestHeaders == null || requestHeaders.isEmpty()
                ? Collections.emptyMap() : Collections.unmodifiableMap(requestHeaders);
        lastRequestedUrl = url == null ? "" : url;
        lastMimeType = mimeType == null ? "" : mimeType;
        this.fallbackPageUrl = isHttpUrl(fallbackPageUrl) ? fallbackPageUrl : "";
        this.cookieScopeUrl = isHttpUrl(cookieScopeUrl) ? cookieScopeUrl : lastRequestedUrl;
        lastStartPositionMs = Math.max(0L, startPositionMs);
        lastAutoplay = autoplay;
        browserFallbackAttempted = false;
        PlaybackEngine target = MediaUrl.handler(url, mimeType) == MediaUrl.Handler.WEB_PAGE
                ? browser : media3;
        activate(target);
        if (target == browser) {
            browser.load(url, mimeType, startPositionMs, autoplay,
                    this.requestHeaders, this.fallbackPageUrl, this.cookieScopeUrl);
        } else {
            media3.load(url, mimeType, startPositionMs, autoplay,
                    this.requestHeaders, this.fallbackPageUrl, this.cookieScopeUrl);
        }
    }

    @Override public void play() { active.play(); }
    @Override public void pause() { active.pause(); }
    @Override public void stop() {
        active.stop();
        fallbackPageUrl = "";
        cookieScopeUrl = "";
        requestHeaders = Collections.emptyMap();
    }
    @Override public void seekTo(long positionMs) { active.seekTo(positionMs); }

    @Override public void setVolume(float volume) {
        this.volume = Float.isNaN(volume) ? 1.0f : Math.max(0.0f, Math.min(1.0f, volume));
        active.setVolume(this.volume);
    }

    @Override public void setMuted(boolean muted) {
        this.muted = muted;
        active.setMuted(muted);
    }

    @Override public void setPlaybackRate(float rate) {
        this.playbackRate = Float.isNaN(rate) ? 1.0f : Math.max(0.25f, Math.min(4.0f, rate));
        active.setPlaybackRate(this.playbackRate);
    }

    @Override public long getPositionMs() { return active.getPositionMs(); }
    @Override public long getDurationMs() { return active.getDurationMs(); }
    @Override public boolean isPlaying() { return active.isPlaying(); }
    @Override public State getState() { return active.getState(); }
    @Override public int getSupportedCommands() { return active.getSupportedCommands(); }

    public String getLastError() {
        if (active instanceof Media3PlaybackEngine) return ((Media3PlaybackEngine) active).getLastError();
        if (active instanceof WebViewPlaybackEngine) return ((WebViewPlaybackEngine) active).getLastError();
        return "";
    }

    @Override public void release() {
        listener = null;
        backendListener = null;
        if (media3 instanceof Media3PlaybackEngine) {
            ((Media3PlaybackEngine) media3).setHtmlFallbackListener(null);
        }
        media3.release();
        browser.release();
    }
}
