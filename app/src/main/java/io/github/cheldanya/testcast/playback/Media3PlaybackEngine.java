package io.github.cheldanya.testcast.playback;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import io.github.cheldanya.testcast.runtime.ReceiverSettings;
import io.github.cheldanya.testcast.cast.MediaUrl;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.HttpUrl;
import okhttp3.Headers;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Media3 implementation of the protocol-neutral playback contract.
 *
 * Cast frames are handled on network worker threads, while ExoPlayer is bound
 * to the main application looper. All player access is marshalled synchronously
 * to that looper so a remote LOAD/PLAY/SEEK never calls ExoPlayer from the
 * socket thread.
 */
@UnstableApi
public final class Media3PlaybackEngine implements PlaybackEngine {
    private static final String TAG = "TestCast/Media3";
    public interface HtmlFallbackListener {
        void onHtmlPageRequired(String url, long startPositionMs, boolean autoplay);
    }

    private volatile HtmlFallbackListener htmlFallbackListener;
    private final ExoPlayer player;
    private final Handler playerHandler;
    private final String playbackUserAgent;
    private final OkHttpClient httpClient;
    private final ExecutorService resolverExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "TestCast-WebMedia-Resolver");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong loadGeneration = new AtomicLong();
    private volatile String playbackReferer = "";
    private volatile Map<String, String> playbackHeaders = Collections.emptyMap();
    private volatile String playbackOriginHost = "";
    private volatile String playbackOriginScheme = "";
    private volatile int playbackOriginPort = -1;
    private volatile String playbackCookieScopeUrl = "";
    // Do not call into CastSessionRouter synchronously from ExoPlayer's application looper.
    private final ExecutorService callbackExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "TestCast-Media3-Callbacks");
        thread.setDaemon(true);
        return thread;
    });

    private volatile Listener listener;
    private volatile String lastError = "";
    private float volume = 1.0f;
    private boolean muted;
    private volatile State lastState = State.IDLE;
    // Cast status polling must never synchronously wait for ExoPlayer's main looper.
    // The router holds its session lock while building MEDIA_STATUS responses.
    private volatile long cachedPositionMs;
    private volatile long cachedDurationMs = -1L;
    private volatile boolean released;
    private final Runnable snapshotRunnable = this::samplePlaybackSnapshot;

    public Media3PlaybackEngine(Context context) {
        playerHandler = new Handler(Looper.getMainLooper());

        Context appContext = context.getApplicationContext();
        playbackUserAgent = CastUserAgent.forContext(appContext);
        Log.i(TAG, "Cast HTTP User-Agent Chromium="
                + CastUserAgent.chromiumVersion(playbackUserAgent)
                + " CrKey=1.56.500000 DeviceType=Chromecast");
        ReceiverSettings receiverSettings = new ReceiverSettings(appContext);
        ProxySelector proxySelector = new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                if (uri == null) throw new IllegalArgumentException("URI is null");
                if (!receiverSettings.isSocksProxyEnabled()) {
                    ProxySelector system = ProxySelector.getDefault();
                    return system == null
                            ? Collections.singletonList(Proxy.NO_PROXY)
                            : system.select(uri);
                }
                if (isLocalHost(uri.getHost())) {
                    return Collections.singletonList(Proxy.NO_PROXY);
                }
                String host = receiverSettings.getSocksProxyHost();
                int port = receiverSettings.getSocksProxyPort();
                if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
                    throw new IllegalStateException("SOCKS5 proxy address is invalid");
                }
                return Collections.singletonList(new Proxy(
                        Proxy.Type.SOCKS, new InetSocketAddress(host.trim(), port)));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException error) {
                Log.w(TAG, "SOCKS5 connection failed for " + uri.getHost()
                        + " via " + address + ": " + error.getMessage());
            }
        };
        this.httpClient = new OkHttpClient.Builder()
                .proxySelector(proxySelector)
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .addInterceptor(chain -> {
                    Request request = chain.request();
                    String referer = WebMediaResolver.safeReferer(
                            playbackReferer, request.url().toString());
                    if (!referer.isEmpty() && request.header("Referer") == null) {
                        request = request.newBuilder().header("Referer", referer).build();
                    }
                    Log.i(TAG, "HTTP request " + request.method() + " "
                            + safeUrl(request.url()) + " headers=" + safeRequestHeaders(request.headers()));
                    Response response = chain.proceed(request);
                    long bodyBytes = response.body() == null
                            ? -1L : response.body().contentLength();
                    Log.i(TAG, "HTTP response code=" + response.code()
                            + " url=" + safeUrl(response.request().url())
                            + " contentType=" + response.header("Content-Type")
                            + " locationHost=" + safeHeaderHost(response.header("Location"))
                            + " server=" + response.header("Server")
                            + " bodyBytes=" + bodyBytes);
                    return response;
                })
                .addNetworkInterceptor(chain -> {
                    Request original = chain.request();
                    Request.Builder requestBuilder = original.newBuilder();
                    boolean sameOrigin = isPlaybackOrigin(original.url());
                    boolean sameCookieScope = isCookieScope(original.url());
                    for (Map.Entry<String, String> header : playbackHeaders.entrySet()) {
                        String name = header.getKey();
                        boolean allowed = true;
                        if ("Cookie".equalsIgnoreCase(name)) {
                            allowed = sameCookieScope;
                        } else if ("Authorization".equalsIgnoreCase(name)
                                || "Referer".equalsIgnoreCase(name)) {
                            allowed = sameOrigin;
                        }
                        if (allowed) requestBuilder.header(name, header.getValue());
                    }
                    return chain.proceed(requestBuilder.build());
                })
                .build();
        OkHttpDataSource.Factory httpFactory = new OkHttpDataSource.Factory(httpClient)
                .setUserAgent(playbackUserAgent);
        DefaultDataSource.Factory dataSourceFactory =
                new DefaultDataSource.Factory(appContext, httpFactory);
        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(appContext)
                // Prefer software codecs when available, but retain hardware decoders as
                // fallbacks. Filtering to softwareOnly caused audio-only playback on
                // devices whose video stream has no matching Google software decoder.
                .setEnableDecoderFallback(true)
                .setMediaCodecSelector((mimeType, requiresSecureDecoder,
                                        requiresTunnelingDecoder) -> {
                    List<MediaCodecInfo> available = MediaCodecSelector.DEFAULT.getDecoderInfos(
                            mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
                    List<MediaCodecInfo> ordered = new ArrayList<>(available.size());
                    List<String> softwareNames = new ArrayList<>();
                    List<String> hardwareNames = new ArrayList<>();
                    for (MediaCodecInfo codec : available) {
                        if (codec.softwareOnly) {
                            ordered.add(codec);
                            softwareNames.add(codec.name);
                        } else {
                            hardwareNames.add(codec.name);
                        }
                    }
                    for (MediaCodecInfo codec : available) {
                        if (!codec.softwareOnly) ordered.add(codec);
                    }
                    Log.i(TAG, "Video/audio decoders mime=" + mimeType
                            + " available=" + available.size()
                            + " softwareFirst=" + softwareNames
                            + " hardwareFallback=" + hardwareNames);
                    return ordered;
                });
        player = new ExoPlayer.Builder(appContext)
                .setRenderersFactory(renderersFactory)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(dataSourceFactory))
                .build();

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
            public void onTracksChanged(Tracks tracks) {
                for (Tracks.Group group : tracks.getGroups()) {
                    String type = group.getType() == C.TRACK_TYPE_VIDEO ? "VIDEO"
                            : group.getType() == C.TRACK_TYPE_AUDIO ? "AUDIO"
                            : "TYPE_" + group.getType();
                    for (int i = 0; i < group.length; i++) {
                        androidx.media3.common.Format format = group.getTrackFormat(i);
                        Log.i(TAG, "Track " + type + " selected=" + group.isTrackSelected(i)
                                + " mime=" + format.sampleMimeType
                                + " codecs=" + format.codecs
                                + " size=" + format.width + "x" + format.height
                                + " language=" + format.language);
                    }
                }
            }

            @Override
            public void onVideoSizeChanged(VideoSize size) {
                Log.i(TAG, "Video size=" + size.width + "x" + size.height
                        + " pixelRatio=" + size.pixelWidthHeightRatio);
            }

            @Override
            public void onRenderedFirstFrame() {
                Log.i(TAG, "First video frame rendered");
            }

            @Override
            public void onPlayerError(androidx.media3.common.PlaybackException error) {
                lastError = "PlaybackException code=" + error.errorCode + ": "
                        + String.valueOf(error.getMessage());
                Log.e(TAG, "Playback failed: " + lastError, error);
                publishState(lastError);
            }
        });
        playerHandler.post(snapshotRunnable);
    }

    private void samplePlaybackSnapshot() {
        if (released) return;
        try {
            cachedPositionMs = Math.max(0L, player.getCurrentPosition());
            long duration = player.getDuration();
            cachedDurationMs = duration == C.TIME_UNSET ? -1L : Math.max(0L, duration);
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not refresh non-blocking playback snapshot", error);
        }
        if (!released) playerHandler.postDelayed(snapshotRunnable, 1_000L);
    }

    public void setHtmlFallbackListener(HtmlFallbackListener listener) {
        htmlFallbackListener = listener;
    }

    @Override
    public void setListener(Listener listener) {
        runOnPlayerThread(() -> {
            this.listener = listener;
            publishState(null);
            return null;
        });
    }

    @Override
    public void load(String url, String mimeType, long startPositionMs, boolean autoplay) {
        load(url, mimeType, startPositionMs, autoplay, Collections.emptyMap(), "", url);
    }

    @Override
    public void load(String url, String mimeType, long startPositionMs, boolean autoplay,
                     Map<String, String> requestHeaders) {
        load(url, mimeType, startPositionMs, autoplay, requestHeaders, "", url);
    }

    @Override
    public void load(String url, String mimeType, long startPositionMs, boolean autoplay,
                     Map<String, String> requestHeaders, String fallbackPageUrl,
                     String cookieScopeUrl) {
        if (url == null || url.trim().isEmpty()) {
            throw new IllegalArgumentException("Media URL is empty");
        }

        String requestedUrl = url.trim();
        MediaUrl.Handler handler = MediaUrl.handler(requestedUrl, mimeType);
        long generation = loadGeneration.incrementAndGet();
        lastError = "";
        playbackHeaders = requestHeaders == null || requestHeaders.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(requestHeaders));

        String explicitReferer = headerValue(playbackHeaders, "Referer");
        String safePageUrl = validHttpUrl(fallbackPageUrl);
        playbackReferer = validHttpUrl(explicitReferer);
        if (playbackReferer.isEmpty()) playbackReferer = safePageUrl;
        playbackCookieScopeUrl = validHttpUrl(cookieScopeUrl);
        if (playbackCookieScopeUrl.isEmpty()) {
            playbackCookieScopeUrl = safePageUrl.isEmpty() ? requestedUrl : safePageUrl;
        }

        HttpUrl origin = HttpUrl.parse(requestedUrl);
        playbackOriginScheme = origin == null ? "" : origin.scheme();
        playbackOriginHost = origin == null ? "" : origin.host();
        playbackOriginPort = origin == null ? -1 : origin.port();
        String suppliedUserAgent = headerValue(playbackHeaders, "User-Agent");
        final String effectiveUserAgent = suppliedUserAgent.isEmpty()
                ? playbackUserAgent : suppliedUserAgent;
        final String initialReferer = playbackReferer;

        Uri uri = Uri.parse(requestedUrl);
        Log.i(TAG, "LOAD handler=" + handler
                + " uri=" + uri.getScheme() + "://" + uri.getHost()
                + " declaredMime=" + String.valueOf(mimeType)
                + " startMs=" + startPositionMs + " autoplay=" + autoplay
                + " customHeaderNames=" + playbackHeaders.keySet()
                + " senderUserAgent=" + !headerValue(playbackHeaders, "User-Agent").isEmpty()
                + " senderCookie=" + !headerValue(playbackHeaders, "Cookie").isEmpty()
                + " refererHost=" + safeHost(playbackReferer)
                + " cookieScopeHost=" + safeHost(playbackCookieScopeUrl));

        if (handler == MediaUrl.Handler.WEB_PAGE || handler == MediaUrl.Handler.UNKNOWN) {
            // Resolve extensionless URLs and static HTML/iframe wrappers away from
            // the player looper. Preserve the sender's browser context for the first request.
            postOnPlayerThread(() -> {
                player.stop();
                player.clearMediaItems();
                publishState(null);
            });
            try {
                resolverExecutor.execute(() -> {
                    try {
                        WebMediaResolver.Result resolved = WebMediaResolver.resolve(
                                httpClient.newBuilder()
                                        .callTimeout(10, TimeUnit.SECONDS)
                                        .readTimeout(8, TimeUnit.SECONDS)
                                        .build(),
                                requestedUrl, effectiveUserAgent, initialReferer);
                        if (generation != loadGeneration.get()) return;
                        Log.i(TAG, "Resolved web/unknown Cast content to "
                                + MediaUrl.handler(resolved.url, resolved.mimeType)
                                + " host=" + safeHost(resolved.url)
                                + " hasReferer=" + !resolved.referer.isEmpty());
                        loadResolved(resolved.url, resolved.mimeType, startPositionMs,
                                autoplay, generation, resolved.referer);
                    } catch (Exception error) {
                        if (generation != loadGeneration.get()) return;
                        boolean browserPage = handler == MediaUrl.Handler.WEB_PAGE
                                || error instanceof WebMediaResolver.BrowserPlaybackRequiredException;
                        HtmlFallbackListener fallback = htmlFallbackListener;
                        if (browserPage && fallback != null) {
                            Log.i(TAG, "Static resolver handed HTML page to browser backend: "
                                    + safeHost(requestedUrl));
                            fallback.onHtmlPageRequired(requestedUrl, startPositionMs, autoplay);
                        } else if (handler == MediaUrl.Handler.UNKNOWN) {
                            Log.w(TAG, "URL preflight did not identify HTML media; "
                                    + "falling back to Media3 sniffing", error);
                            loadResolved(requestedUrl, mimeType, startPositionMs,
                                    autoplay, generation, initialReferer);
                        } else {
                            String message = "HTML/iframe handler: " + error.getClass().getSimpleName()
                                    + ": " + String.valueOf(error.getMessage());
                            lastError = message;
                            Log.e(TAG, message, error);
                            runOnPlayerThread(() -> {
                                publishState(message);
                                return null;
                            });
                        }
                    }
                });
            } catch (RejectedExecutionException shutdown) {
                if (handler == MediaUrl.Handler.UNKNOWN) {
                    loadResolved(requestedUrl, mimeType, startPositionMs, autoplay,
                            generation, initialReferer);
                } else {
                    lastError = "HTML/iframe resolver is shutting down";
                    publishLoadFailure(lastError);
                }
            }
            return;
        }

        loadResolved(requestedUrl, mimeType, startPositionMs, autoplay, generation, playbackReferer);
    }

    private static String headerValue(Map<String, String> headers, String name) {
        if (headers == null || name == null) return "";
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && name.equalsIgnoreCase(entry.getKey())
                    && entry.getValue() != null) return entry.getValue().trim();
        }
        return "";
    }

    private static String validHttpUrl(String value) {
        if (value == null || value.trim().isEmpty()) return "";
        HttpUrl parsed = HttpUrl.parse(value.trim());
        return parsed == null ? "" : parsed.toString();
    }

    private boolean isPlaybackOrigin(HttpUrl url) {
        return url != null && !playbackOriginHost.isEmpty()
                && playbackOriginHost.equalsIgnoreCase(url.host())
                && playbackOriginScheme.equalsIgnoreCase(url.scheme())
                && playbackOriginPort == url.port();
    }

    private boolean isCookieScope(HttpUrl url) {
        if (url == null || playbackCookieScopeUrl.isEmpty()) return false;
        HttpUrl scope = HttpUrl.parse(playbackCookieScopeUrl);
        if (scope == null || !scope.host().equalsIgnoreCase(url.host())) return false;
        return !"https".equalsIgnoreCase(scope.scheme()) || "https".equalsIgnoreCase(url.scheme());
    }

    private void loadResolved(String url, String mimeType, long startPositionMs,
                              boolean autoplay, long generation, String referer) {
        if (generation != loadGeneration.get()) return;

        Uri uri = Uri.parse(url.trim());
        String effectiveMimeType = MediaUrl.playbackMimeType(url, mimeType);
        MediaItem.Builder item = new MediaItem.Builder().setUri(uri);
        if (!effectiveMimeType.isEmpty()) item.setMimeType(effectiveMimeType);

        String resolvedReferer = validHttpUrl(referer);
        if (!resolvedReferer.isEmpty()) playbackReferer = resolvedReferer;
        try {
            postOnPlayerThread(() -> {
                if (generation != loadGeneration.get()) return;
                try {
                    cachedPositionMs = Math.max(0L, startPositionMs);
                    cachedDurationMs = -1L;
                    player.setMediaItem(item.build(), Math.max(0L, startPositionMs));
                    player.setPlayWhenReady(autoplay);
                    player.prepare();
                } catch (RuntimeException error) {
                    lastError = "Media3 could not load resolved media: "
                            + String.valueOf(error.getMessage());
                    Log.e(TAG, lastError, error);
                    publishState(lastError);
                }
            });
        } catch (RuntimeException error) {
            lastError = "Media3 could not load resolved media: " + String.valueOf(error.getMessage());
            Log.e(TAG, lastError, error);
            publishLoadFailure(lastError);
        }
    }

    private void publishLoadFailure(String message) {
        try {
            runOnPlayerThread(() -> {
                publishState(message);
                return null;
            });
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not publish media resolution failure", error);
        }
    }

    private static String safeHost(String value) {
        try {
            String host = Uri.parse(value).getHost();
            return host == null ? "<unknown>" : host;
        } catch (RuntimeException ignored) {
            return "<invalid-url>";
        }
    }

    @Override
    public void play() {
        postOnPlayerThread(player::play);
    }

    @Override
    public void pause() {
        postOnPlayerThread(player::pause);
    }

    @Override
    public void stop() {
        loadGeneration.incrementAndGet();
        cachedPositionMs = 0L;
        cachedDurationMs = -1L;
        playbackReferer = "";
        playbackHeaders = Collections.emptyMap();
        playbackOriginHost = "";
        playbackOriginScheme = "";
        playbackOriginPort = -1;
        playbackCookieScopeUrl = "";
        postOnPlayerThread(() -> {
            player.stop();
            player.clearMediaItems();
            publishState(null);
        });
    }

    @Override
    public void seekTo(long positionMs) {
        cachedPositionMs = Math.max(0L, positionMs);
        postOnPlayerThread(() -> player.seekTo(Math.max(0L, positionMs)));
    }

    @Override
    public void setVolume(float volume) {
        this.volume = clamp(volume, 0.0f, 1.0f);
        postOnPlayerThread(this::applyVolume);
    }

    @Override
    public void setMuted(boolean muted) {
        this.muted = muted;
        postOnPlayerThread(this::applyVolume);
    }

    @Override
    public void setPlaybackRate(float rate) {
        float safeRate = clamp(rate, 0.25f, 4.0f);
        postOnPlayerThread(() ->
                player.setPlaybackParameters(new PlaybackParameters(safeRate)));
    }

    @Override
    public long getPositionMs() {
        return Math.max(0L, cachedPositionMs);
    }

    @Override
    public long getDurationMs() {
        return cachedDurationMs;
    }

    @Override
    public boolean isPlaying() {
        return lastState == State.READY;
    }

    @Override
    public State getState() {
        return lastState;
    }

    @Override
    public int getSupportedCommands() {
        return COMMAND_PLAY_PAUSE | COMMAND_SEEK | COMMAND_SET_VOLUME
                | COMMAND_SET_MUTED | COMMAND_SET_RATE;
    }

    /** Exposed for the Android TV video surface. Call from the UI thread. */
    public ExoPlayer getPlayer() {
        return player;
    }

    public String getLastError() {
        return lastError;
    }

    @Override
    public void release() {
        released = true;
        playerHandler.removeCallbacks(snapshotRunnable);
        listener = null;
        htmlFallbackListener = null;
        loadGeneration.incrementAndGet();
        resolverExecutor.shutdownNow();
        playbackReferer = "";
        playbackHeaders = Collections.emptyMap();
        playbackOriginHost = "";
        playbackOriginScheme = "";
        playbackOriginPort = -1;
        playbackCookieScopeUrl = "";
        try {
            runOnPlayerThread(() -> {
                player.release();
                return null;
            });
        } finally {
            callbackExecutor.shutdown();
        }
    }



    private static String sanitizeDiagnosticText(String value) {
        if (value == null) return "";
        return value.replaceAll(
                "(?i)(access_token|refresh_token|token|key|sig|signature|auth|secret)=([^& ]+)",
                "$1=[redacted]");
    }

    private static String safeUrl(HttpUrl url) {
        return url.newBuilder().query(null).fragment(null).build().toString();
    }

    private static String safeHeaderHost(String value) {
        if (value == null || value.isEmpty()) return "";
        HttpUrl url = HttpUrl.parse(value);
        if (url == null) return "<present>";
        String authority = url.scheme() + "://" + url.host();
        int defaultPort = "https".equalsIgnoreCase(url.scheme()) ? 443 : 80;
        return url.port() == defaultPort ? authority : authority + ":" + url.port();
    }

    private static String safeHeader(String value) {
        return sanitizeDiagnosticText(value);
    }

    private static String safeRequestHeaders(Headers headers) {
        StringBuilder result = new StringBuilder();
        String[] names = {"User-Agent", "Accept", "Accept-Encoding", "Referer", "Origin", "Range"};
        for (String name : names) {
            String value = headers.get(name);
            if (value != null) {
                if (result.length() > 0) result.append(", ");
                String safeValue = "Referer".equalsIgnoreCase(name)
                        || "Origin".equalsIgnoreCase(name)
                        ? safeHeaderHost(value) : safeHeader(value);
                result.append(name).append("=").append(safeValue);
            }
        }
        String cookie = headers.get("Cookie");
        if (cookie != null) {
            if (result.length() > 0) result.append(", ");
            result.append("Cookie=<present; chars=").append(cookie.length()).append('>');
        }
        String authorization = headers.get("Authorization");
        if (authorization != null) {
            if (result.length() > 0) result.append(", ");
            result.append("Authorization=<present>");
        }
        return result.toString();
    }

    private static boolean isLocalHost(String value) {
        if (value == null || value.isEmpty()) return false;
        String host = value.toLowerCase(java.util.Locale.US);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if ("localhost".equals(host) || host.endsWith(".localhost")
                || host.endsWith(".local")) return true;
        if (host.startsWith("::1") || host.startsWith("fe80:")
                || host.startsWith("fc") || host.startsWith("fd")) return true;

        String[] parts = host.split("\\.");
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        try {
            for (int i = 0; i < 4; i++) {
                if (parts[i].isEmpty() || parts[i].length() > 3) return false;
                octets[i] = Integer.parseInt(parts[i]);
                if (octets[i] < 0 || octets[i] > 255) return false;
            }
        } catch (NumberFormatException ignored) {
            return false;
        }
        return octets[0] == 10
                || octets[0] == 127
                || (octets[0] == 169 && octets[1] == 254)
                || (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31)
                || (octets[0] == 192 && octets[1] == 168);
    }

    private void applyVolume() {
        player.setVolume(muted ? 0.0f : volume);
    }

    private void publishState(String error) {
        State next = mapState(player.getPlaybackState(), player.getPlayWhenReady(),
                error != null || player.getPlayerError() != null);
        if (next != lastState || error != null) {
            lastState = next;
            Listener target = listener;
            if (target != null) {
                try {
                    callbackExecutor.execute(() -> {
                        // LOAD may hold the Cast router lock while waiting for this looper.
                        // Delivering on a separate thread prevents the reverse lock order.
                        if (listener == target) {
                            try {
                                target.onStateChanged(next, error);
                            } catch (RuntimeException callbackError) {
                                Log.e(TAG, "Playback state callback failed", callbackError);
                            }
                        }
                    });
                } catch (RejectedExecutionException ignored) {
                    // The service is already shutting down.
                }
            }
        }
    }

    /** Enqueue player mutations without waiting while a Cast/session lock is held. */
    private void postOnPlayerThread(Runnable operation) {
        if (released) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            operation.run();
            return;
        }
        if (!playerHandler.post(() -> {
            if (released) return;
            try {
                operation.run();
            } catch (RuntimeException error) {
                Log.e(TAG, "Asynchronous Media3 command failed", error);
            }
        })) {
            Log.w(TAG, "Media3 main-thread handler rejected an asynchronous command");
        }
    }

    private <T> T runOnPlayerThread(Callable<T> operation) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return operation.call();
            } catch (RuntimeException error) {
                throw error;
            } catch (Exception error) {
                throw new IllegalStateException("Media3 operation failed", error);
            }
        }

        FutureTask<T> task = new FutureTask<>(operation);
        if (!playerHandler.post(task)) {
            throw new IllegalStateException("Media3 main-thread handler is unavailable");
        }
        try {
            return task.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for Media3", error);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IllegalStateException("Media3 operation failed", cause);
        } catch (TimeoutException error) {
            throw new IllegalStateException("Media3 main thread timed out", error);
        }
    }

    private static State mapState(int playbackState, boolean playWhenReady, boolean hasError) {
        if (hasError) return State.ERROR;
        if (playbackState == Player.STATE_BUFFERING) return State.BUFFERING;
        if (playbackState == Player.STATE_READY) {
            return playWhenReady ? State.READY : State.PAUSED;
        }
        if (playbackState == Player.STATE_ENDED) return State.ENDED;
        return State.IDLE;
    }

    private static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
