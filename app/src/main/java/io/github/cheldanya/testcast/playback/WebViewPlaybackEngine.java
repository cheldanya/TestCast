package io.github.cheldanya.testcast.playback;

import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import io.github.cheldanya.testcast.runtime.ReceiverSettings;

import org.json.JSONObject;

import java.net.URI;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Browser-backed playback for HTML receiver URLs. Remote page JavaScript runs
 * inside Chromium, but no JavaScript interface is exposed to page content.
 * Native Cast commands are applied to HTMLMediaElement instances through
 * evaluateJavascript and state is sampled back through its result callback.
 */
public final class WebViewPlaybackEngine implements PlaybackEngine {
    private static final String TAG = "TestCast/WebView";
    private static final String MEDIA_STATE_SCRIPT =
            "(function(){var found=[];function scan(d,n){if(!d||n>4)return;"
            + "try{var e=d.querySelectorAll('video,audio');for(var i=0;i<e.length;i++)found.push(e[i]);"
            + "var f=d.querySelectorAll('iframe');for(var j=0;j<f.length;j++){"
            + "try{if(f[j].contentDocument)scan(f[j].contentDocument,n+1);}catch(x){}}"
            + "}catch(x){}}scan(document,0);var v=found.filter(function(x){return !x.paused&&!x.ended;})[0]||found[0];"
            + "if(!v)return {count:found.length,readyState:0,paused:true,ended:false,currentTime:0,duration:-1};"
            + "return {count:found.length,readyState:v.readyState,paused:v.paused,ended:v.ended,"
            + "currentTime:Number(v.currentTime)||0,duration:isFinite(v.duration)?Number(v.duration):-1,"
            + "error:v.error?String(v.error.code):''};})()";

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong loadGeneration = new AtomicLong();
    private final ExecutorService callbacks = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "TestCast-WebView-Callbacks");
        thread.setDaemon(true);
        return thread;
    });

    private volatile Listener listener;
    private volatile WebView webView;
    private volatile State state = State.IDLE;
    private volatile String lastError = "";
    private volatile long positionMs;
    private volatile long durationMs = -1L;
    private volatile boolean playing;
    private volatile String requestedUrl = "";
    private volatile boolean autoplay;
    private volatile long pendingStartMs;
    private volatile boolean pageLoaded;
    private volatile long pageFinishedAtMs;
    private volatile boolean autoplayAttempted;
    private float volume = 1.0f;
    private boolean muted;
    private float playbackRate = 1.0f;

    private final Runnable poller = new Runnable() {
        @Override public void run() {
            WebView target = webView;
            if (target == null || requestedUrl.isEmpty()) return;
            final long generation = loadGeneration.get();
            try {
                target.evaluateJavascript(MEDIA_STATE_SCRIPT,
                        value -> acceptMediaState(generation, value));
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not sample HTML media state", error);
            }
            main.postDelayed(this, 1000L);
        }
    };

    public WebViewPlaybackEngine(Context context) {
        this.appContext = context.getApplicationContext();
    }

    /** Attaches the Activity-owned WebView; the page itself receives no native bridge. */
    public void attach(WebView view, WebChromeClient chromeClient) {
        if (view == null) throw new IllegalArgumentException("WebView is null");
        main.post(() -> {
            webView = view;
            configure(view, chromeClient);
            String url = requestedUrl;
            if (!url.isEmpty() && !url.equals(view.getUrl())) {
                applyProxyAndLoad(view, url, loadGeneration.get());
            } else if (!url.isEmpty()) {
                main.removeCallbacks(poller);
                main.post(poller);
            }
        });
    }

    /** Detaches without stopping the session; Activity recreation can reattach it. */
    public void detach(WebView view) {
        main.post(() -> {
            if (webView == view) {
                main.removeCallbacks(poller);
                webView = null;
            }
        });
    }

    private void configure(WebView view, WebChromeClient chromeClient) {
        WebSettings settings = view.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportMultipleWindows(false);
        settings.setGeolocationEnabled(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.setSafeBrowsingEnabled(true);
        }
        view.setBackgroundColor(Color.BLACK);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookies.setAcceptThirdPartyCookies(view, true);
        }

        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView web,
                                                               WebResourceRequest request) {
                String scheme = request == null || request.getUrl() == null
                        ? "" : request.getUrl().getScheme();
                return !isHttpScheme(scheme) && !"about".equalsIgnoreCase(scheme);
            }

            @Override public void onPageStarted(WebView web, String url,
                                                android.graphics.Bitmap favicon) {
                if (url == null || "about:blank".equalsIgnoreCase(url)) return;
                pageLoaded = false;
                pageFinishedAtMs = 0L;
                autoplayAttempted = false;
                positionMs = 0L;
                durationMs = -1L;
                playing = false;
                publish(State.BUFFERING, null);
                Log.i(TAG, "Page started: " + safeUrl(url));
            }

            @Override public void onPageFinished(WebView web, String url) {
                if (url == null || "about:blank".equalsIgnoreCase(url)) return;
                pageLoaded = true;
                pageFinishedAtMs = SystemClock.elapsedRealtime();
                Log.i(TAG, "Page finished: " + safeUrl(url));
                main.removeCallbacks(poller);
                main.post(poller);
            }

            @Override public void onReceivedError(WebView web, WebResourceRequest request,
                                                  WebResourceError error) {
                if (request != null && request.isForMainFrame() && error != null) {
                    fail("Web page load failed: " + error.getErrorCode()
                            + " " + error.getDescription());
                }
            }

            @Override public void onReceivedHttpError(WebView web, WebResourceRequest request,
                                                      android.webkit.WebResourceResponse response) {
                if (request != null && request.isForMainFrame() && response != null
                        && response.getStatusCode() >= 400) {
                    fail("Web page HTTP " + response.getStatusCode());
                }
            }

            @Override public void onReceivedSslError(WebView web, SslErrorHandler handler,
                                                      android.net.http.SslError error) {
                handler.cancel();
                fail("TLS certificate validation failed");
            }

            @Override public boolean onRenderProcessGone(WebView web,
                                                         android.webkit.RenderProcessGoneDetail detail) {
                fail("WebView renderer process exited");
                return true;
            }
        });
        view.setWebChromeClient(chromeClient == null ? new WebChromeClient() : chromeClient);
    }

    @Override public void setListener(Listener listener) {
        this.listener = listener;
        publish(state, null);
    }

    @Override public void load(String url, String mimeType, long startPositionMs, boolean autoplay) {
        String safe = validateHttpUrl(url);
        long generation = loadGeneration.incrementAndGet();
        requestedUrl = safe;
        this.autoplay = autoplay;
        this.pendingStartMs = Math.max(0L, startPositionMs);
        this.pageLoaded = false;
        this.pageFinishedAtMs = 0L;
        this.autoplayAttempted = false;
        this.positionMs = this.pendingStartMs;
        this.durationMs = -1L;
        this.playing = false;
        this.lastError = "";
        publish(State.BUFFERING, null);
        main.post(() -> {
            WebView target = webView;
            if (target == null || generation != loadGeneration.get()) return;
            main.removeCallbacks(poller);
            target.stopLoading();
            applyProxyAndLoad(target, safe, generation);
        });
    }

    private void applyProxyAndLoad(WebView target, String url, long generation) {
        ReceiverSettings settings = new ReceiverSettings(appContext);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (settings.isSocksProxyEnabled()) {
                Log.w(TAG, "Installed WebView does not support proxy override; using system route");
            }
            loadIntoView(target, url, generation);
            return;
        }

        Executor mainExecutor = command -> main.post(command);
        try {
            ProxyController controller = ProxyController.getInstance();
            if (settings.isSocksProxyEnabled()) {
                String host = settings.getSocksProxyHost();
                int port = settings.getSocksProxyPort();
                if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
                    fail("SOCKS5 proxy settings are invalid");
                    return;
                }
                ProxyConfig config = new ProxyConfig.Builder()
                        .addProxyRule("socks://" + host.trim() + ":" + port).build();
                controller.setProxyOverride(config, mainExecutor,
                        () -> loadIntoView(target, url, generation));
            } else {
                controller.clearProxyOverride(mainExecutor,
                        () -> loadIntoView(target, url, generation));
            }
        } catch (RuntimeException error) {
            Log.e(TAG, "Could not apply WebView proxy configuration", error);
            loadIntoView(target, url, generation);
        }
    }

    private void loadIntoView(WebView target, String url, long generation) {
        if (target != webView || generation != loadGeneration.get()) return;
        Log.i(TAG, "Loading browser-backed Cast page: " + safeUrl(url));
        target.loadUrl(url);
    }

    @Override public void play() {
        autoplay = true;
        runOnView(this::playScript);
    }

    @Override public void pause() {
        autoplay = false;
        runOnView(this::pauseScript);
    }

    @Override public void stop() {
        loadGeneration.incrementAndGet();
        requestedUrl = "";
        pageLoaded = false;
        positionMs = Math.max(0L, positionMs);
        playing = false;
        main.removeCallbacks(poller);
        publish(State.IDLE, null);
        runOnView(view -> {
            view.stopLoading();
            view.loadUrl("about:blank");
        });
    }

    @Override public void seekTo(long positionMs) {
        long target = Math.max(0L, positionMs);
        this.positionMs = durationMs > 0L ? Math.min(target, durationMs) : target;
        runOnView(view -> evaluateMedia(view,
                "v.currentTime=" + String.format(java.util.Locale.US, "%.3f", this.positionMs / 1000.0d) + ";"));
    }

    @Override public void setVolume(float volume) {
        this.volume = clamp(volume);
        runOnView(view -> evaluateMedia(view,
                "v.volume=" + String.format(java.util.Locale.US, "%.3f", this.volume) + ";"));
    }

    @Override public void setMuted(boolean muted) {
        this.muted = muted;
        runOnView(view -> evaluateMedia(view, "v.muted=" + muted + ";"));
    }

    @Override public void setPlaybackRate(float rate) {
        this.playbackRate = Math.max(0.25f, Math.min(4.0f, rate));
        runOnView(view -> evaluateMedia(view,
                "v.playbackRate=" + String.format(java.util.Locale.US, "%.3f", this.playbackRate) + ";"));
    }

    private void playScript(WebView view) {
        evaluateMedia(view, "var p=v.play();if(p&&p.catch)p.catch(function(){});");
    }

    private void pauseScript(WebView view) {
        evaluateMedia(view, "v.pause();");
    }

    private interface ViewAction { void run(WebView view); }

    private void runOnView(ViewAction action) {
        main.post(() -> {
            WebView target = webView;
            if (target != null) action.run(target);
        });
    }

    private static void evaluateMedia(WebView view, String operation) {
        String script = "(function(){var found=[];function scan(d,n){if(!d||n>4)return;"
                + "try{var e=d.querySelectorAll('video,audio');for(var i=0;i<e.length;i++)found.push(e[i]);"
                + "var f=d.querySelectorAll('iframe');for(var j=0;j<f.length;j++){"
                + "try{if(f[j].contentDocument)scan(f[j].contentDocument,n+1);}catch(x){}}"
                + "}catch(x){}}scan(document,0);found.forEach(function(v){try{" + operation
                + "}catch(x){}});return found.length;})()";
        try { view.evaluateJavascript(script, null); }
        catch (RuntimeException error) { Log.w(TAG, "HTML media command failed", error); }
    }

    private void acceptMediaState(long generation, String value) {
        if (generation != loadGeneration.get() || value == null || "null".equals(value)) return;
        try {
            JSONObject sample = new JSONObject(value);
            int count = sample.optInt("count", 0);
            int readyState = sample.optInt("readyState", 0);
            boolean paused = sample.optBoolean("paused", true);
            boolean ended = sample.optBoolean("ended", false);
            double current = sample.optDouble("currentTime", 0.0d);
            double duration = sample.optDouble("duration", -1.0d);

            if (!Double.isNaN(current) && !Double.isInfinite(current) && current >= 0.0d) {
                positionMs = (long) (current * 1000.0d);
            }
            if (!Double.isNaN(duration) && !Double.isInfinite(duration) && duration >= 0.0d) {
                durationMs = (long) (duration * 1000.0d);
            } else {
                durationMs = -1L;
            }
            playing = count > 0 && !paused && !ended;

            if (ended) {
                publish(State.ENDED, null);
            } else if (count > 0 && readyState >= 2) {
                if (pendingStartMs > 0L) {
                    long start = pendingStartMs;
                    pendingStartMs = 0L;
                    evaluateMedia(webView, "v.currentTime="
                            + String.format(java.util.Locale.US, "%.3f", start / 1000.0d) + ";");
                }
                if (autoplay && !autoplayAttempted && paused) {
                    autoplayAttempted = true;
                    runOnView(this::playScript);
                }
                publish(State.READY, null);
            } else if (count > 0) {
                publish(State.BUFFERING, null);
            } else if (pageLoaded
                    && SystemClock.elapsedRealtime() - pageFinishedAtMs >= 1800L) {
                // Some sites keep their player in a cross-origin iframe. The page
                // is usable even though Chromium's same-origin policy hides its DOM.
                publish(State.READY, null);
            }
        } catch (Exception error) {
            Log.w(TAG, "Could not parse WebView media state", error);
        }
    }

    private void fail(String message) {
        lastError = message == null ? "WebView playback failed" : message;
        Log.e(TAG, lastError);
        publish(State.ERROR, lastError);
    }

    private void publish(State next, String error) {
        state = next;
        Listener current = listener;
        if (current == null) return;
        try {
            callbacks.execute(() -> {
                Listener latest = listener;
                if (latest != null) latest.onStateChanged(next, error);
            });
        } catch (RejectedExecutionException ignored) { }
    }

    @Override public long getPositionMs() { return Math.max(0L, positionMs); }
    @Override public long getDurationMs() { return durationMs; }
    @Override public boolean isPlaying() { return playing; }
    @Override public State getState() { return state; }
    @Override public int getSupportedCommands() {
        return COMMAND_PLAY_PAUSE | COMMAND_SEEK | COMMAND_SET_VOLUME
                | COMMAND_SET_MUTED | COMMAND_SET_RATE;
    }

    public String getLastError() { return lastError; }

    @Override public void release() {
        stop();
        WebView view = webView;
        if (view != null) detach(view);
        callbacks.shutdownNow();
    }

    private static String validateHttpUrl(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Web page URL is empty");
        }
        try {
            URI uri = URI.create(value.trim());
            String scheme = uri.getScheme();
            if (uri.getHost() == null || !isHttpScheme(scheme)) {
                throw new IllegalArgumentException("Only absolute HTTP(S) pages can use WebView playback");
            }
            return uri.toString();
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid WebView page URL", error);
        }
    }

    private static boolean isHttpScheme(String scheme) {
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static float clamp(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) return 1.0f;
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    private static String safeUrl(String value) {
        try {
            URI uri = URI.create(value);
            return uri.getScheme() + "://" + uri.getHost()
                    + (uri.getRawQuery() == null ? "" : "?<redacted>");
        } catch (RuntimeException error) { return "<invalid-url>"; }
    }
}
