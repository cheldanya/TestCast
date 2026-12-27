package io.github.cheldanya.testcast.cast;

import io.github.cheldanya.testcast.playback.PlaybackEngine;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cast media-namespace state machine.
 * It is transport-independent: a Cast V2 adapter supplies JSON payloads and
 * routes the returned messages to sender IDs.
 */
public final class CastMediaController implements PlaybackEngine.Listener {
    public static final String MEDIA_NAMESPACE = "urn:x-cast:com.google.cast.media";
    private static final long BUFFERING_TIMEOUT_MS = 20_000L;

    public interface Clock {
        long nowMs();
    }

    public static final class Outbound {
        public final String recipient;
        public final String excludeRecipient;
        public final String payload;

        private Outbound(String recipient, String excludeRecipient, String payload) {
            this.recipient = recipient;
            this.excludeRecipient = excludeRecipient;
            this.payload = payload;
        }

        static Outbound to(String recipient, String payload) {
            return new Outbound(recipient, null, payload);
        }

        static Outbound broadcast(String excludeRecipient, String payload) {
            return new Outbound(null, excludeRecipient, payload);
        }

        static Outbound everyone(String payload) {
            return new Outbound(null, null, payload);
        }
    }

    public enum State { IDLE, BUFFERING, PLAYING, PAUSED }

    private final PlaybackEngine player;
    private final Clock clock;
    private final boolean emitStateEvents;
    private State state = State.IDLE;
    private JSONObject media = new JSONObject();
    private boolean active;
    private boolean prepared;
    private boolean autoplay = true;
    private boolean muted;
    private float volume = 1.0f;
    private float playbackRate = 1.0f;
    private String idleReason = "NONE";
    private String loadSender = "";
    private int loadRequestId;
    private int mediaSessionId;
    private long bufferingStartedAt;
    private long pendingStartMs;
    private int startSeekAttempts;
    private long lastPositionMs;
    private Long positionOverrideMs;
    private String lastLoadFingerprint = "";
    private long lastLoadAtMs = Long.MIN_VALUE;

    public CastMediaController(PlaybackEngine player, boolean emitStateEvents, Clock clock) {
        this.player = player;
        this.emitStateEvents = emitStateEvents;
        this.clock = clock;
    }

    public CastMediaController(PlaybackEngine player) {
        this(player, true, System::currentTimeMillis);
    }

    @Override
    public synchronized void onStateChanged(PlaybackEngine.State playbackState,
                                            String errorMessage) {
        onPlaybackStateChanged(playbackState, errorMessage);
    }

    public synchronized boolean isActive() {
        return active;
    }

    /** Handles one decoded media-namespace JSON payload. */
    public synchronized List<Outbound> handle(String senderId, String jsonPayload) {
        List<Outbound> output = new ArrayList<>();
        final JSONObject request;
        try {
            request = new JSONObject(jsonPayload);
        } catch (JSONException malformed) {
            output.add(Outbound.to(senderId, invalidRequest(0)));
            return output;
        }

        int requestId = request.optInt("requestId", 0);
        String type = request.optString("type", "");
        switch (type) {
            case "GET_STATUS":
                output.add(Outbound.to(senderId, status(requestId, active)));
                break;
            case "LOAD":
                load(senderId, requestId, request, output);
                break;
            case "PLAY":
            case "PAUSE":
                playPause(senderId, requestId, "PLAY".equals(type), output);
                break;
            case "STOP":
                stop(senderId, requestId, output);
                break;
            case "SEEK":
                seek(senderId, requestId, request, output);
                break;
            case "SET_VOLUME":
                setVolume(senderId, requestId, request, output);
                break;
            case "SET_PLAYBACK_RATE":
                setPlaybackRate(senderId, requestId, request, output);
                break;
            case "QUEUE_GET_ITEM_IDS":
                output.add(Outbound.to(senderId, queueIds(requestId)));
                break;
            case "EDIT_TRACKS_INFO":
                // Track selection is currently receiver-managed. Acknowledge the
                // request with the current media state instead of rejecting the
                // sender's otherwise valid playback session.
                output.add(Outbound.to(senderId, status(requestId, active)));
                break;
            default:
                output.add(Outbound.to(senderId, invalidRequest(requestId)));
                break;
        }
        return output;
    }

    static String resolvePlayableUrl(JSONObject media) {
        if (media == null) return "";
        String[] candidates = {
                media.optString("contentUrl", "").trim(),
                media.optString("contentId", "").trim(),
                media.optString("entity", "").trim()
        };
        for (String candidate : candidates) {
            String url = MediaUrl.extractHttpUrl(candidate);
            if (!url.isEmpty()) return url;
        }
        return "";
    }

    static boolean containsYouTubePage(JSONObject media) {
        if (media == null) return false;
        String[] fields = {"contentUrl", "contentId", "entity"};
        for (String field : fields) {
            if (MediaUrl.containsYouTubePage(media.optString(field, ""))) return true;
        }
        return false;
    }

    private void load(String senderId, int requestId, JSONObject request, List<Outbound> output) {
        JSONObject requestedMedia = request.optJSONObject("media");
        String contentId = requestedMedia == null ? "" : resolvePlayableUrl(requestedMedia);
        if (containsYouTubePage(requestedMedia)) {
            output.add(Outbound.to(senderId, loadFailed(requestId, "YOUTUBE_USES_DIAL")));
            return;
        }
        if (contentId.isEmpty()) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
            return;
        }

        double startSeconds = request.optDouble("currentTime", 0.0d);
        if (Double.isNaN(startSeconds) || Double.isInfinite(startSeconds) || startSeconds < 0.0d) {
            startSeconds = 0.0d;
        }
        pendingStartMs = secondsToMs(startSeconds);
        boolean requestedAutoplay = request.optBoolean("autoplay", true);
        String sender = senderId == null ? "" : senderId;
        String fingerprint = sender + "\n" + requestedMedia.toString()
                + "\n" + requestedAutoplay + "\n" + pendingStartMs;
        long now = clock.nowMs();
        if (active && fingerprint.equals(lastLoadFingerprint)
                && now >= lastLoadAtMs && now - lastLoadAtMs <= 1_500L) {
            // Some Cast senders retry the exact LOAD before they process our reply.
            // Acknowledge the new requestId without restarting the decoder or surface.
            output.add(Outbound.to(senderId, status(requestId, true)));
            return;
        }
        boolean wasActive = active;
        if (!wasActive) mediaSessionId++;
        lastLoadFingerprint = fingerprint;
        lastLoadAtMs = now;
        lastPositionMs = pendingStartMs;
        positionOverrideMs = null;
        startSeekAttempts = 0;
        autoplay = requestedAutoplay;
        media = deepCopy(requestedMedia);
        active = true;
        prepared = false;
        state = State.BUFFERING;
        idleReason = "NONE";
        bufferingStartedAt = clock.nowMs();
        playbackRate = 1.0f;
        loadSender = sender;
        loadRequestId = requestId;

        try {
            player.setPlaybackRate(1.0f);
            String declaredMime = media.optString("contentType", "");
            // Some senders wrap the real URL in a JSON contentId and label the
            // wrapper application/json. Never pass that wrapper MIME to a media decoder.
            if (MediaUrl.isJsonMime(declaredMime)) declaredMime = "";
            Map<String, String> requestHeaders = extractRequestHeaders(request, media);
            String fallbackPageUrl = extractFallbackPageUrl(
                    request, media, contentId, requestHeaders);
            // Sender cookies belong to the originating page, not necessarily the CDN URL.
            // WVC commonly supplies a signed media URL on a different host from Referer/pageUrl.
            String cookieScopeUrl = isHttpUrl(fallbackPageUrl) ? fallbackPageUrl : contentId;
            player.load(contentId, MediaUrl.playbackMimeType(contentId, declaredMime),
                    pendingStartMs, autoplay, requestHeaders, fallbackPageUrl, cookieScopeUrl);
            output.add(Outbound.to(senderId, status(requestId, true)));
            output.add(Outbound.broadcast(senderId, status(0, true)));
        } catch (RuntimeException failure) {
            safeStop();
            endSession("ERROR");
            output.add(Outbound.to(senderId, simple("LOAD_FAILED", requestId)));
        }
    }

    static Map<String, String> extractRequestHeaders(JSONObject request, JSONObject media) {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        copyHeaderContainers(result, request, 0);
        if (media != null) copyHeaderContainers(result, media, 0);
        return result.isEmpty() ? Collections.emptyMap()
                : Collections.unmodifiableMap(result);
    }

    private static void copyHeaderContainers(Map<String, String> target, JSONObject source, int depth) {
        if (source == null || depth > 3 || target.size() >= 16) return;
        JSONArray names = source.names();
        if (names == null) return;
        for (int i = 0; i < names.length() && target.size() < 16; i++) {
            String key = names.optString(i, "");
            Object value = source.opt(key);
            String normalized = key.toLowerCase(Locale.US);
            if (isHeaderContainerKey(normalized)) {
                copyHeaderContainerValue(target, value);
            } else if (isDirectHeaderKey(normalized)) {
                putHeader(target, key, value);
            } else if ("useragent".equals(normalized) || "user_agent".equals(normalized)) {
                putHeader(target, "User-Agent", value);
            } else if ("cookieheader".equals(normalized) || "cookie_header".equals(normalized)
                    || "cookiestring".equals(normalized) || "cookie_string".equals(normalized)) {
                putHeader(target, "Cookie", value);
            } else if ("cookies".equals(normalized) || "cookiemap".equals(normalized)
                    || "cookie_map".equals(normalized)) {
                copyCookieValue(target, value);
            }
            if (value instanceof JSONObject) {
                copyHeaderContainers(target, (JSONObject) value, depth + 1);
            } else if (value instanceof JSONArray) {
                copyNestedHeaderArrays(target, (JSONArray) value, depth + 1);
            }
        }
    }

    private static boolean isHeaderContainerKey(String key) {
        return "headers".equals(key) || "requestheaders".equals(key)
                || "request_headers".equals(key) || "httpheaders".equals(key)
                || "http_headers".equals(key) || "headers_json".equals(key)
                || "rawheaders".equals(key)
                || "android.media.intent.extra.http_headers".equals(key)
                || "android.media.intent.extra.httpheaders".equals(key);
    }

    private static boolean isDirectHeaderKey(String key) {
        return !canonicalRequestHeader(key).isEmpty();
    }

    private static void copyHeaderContainerValue(Map<String, String> target, Object value) {
        if (value instanceof JSONObject) {
            copyHeaderObject(target, (JSONObject) value);
            return;
        }
        if (value instanceof JSONArray) {
            copyHeaderArray(target, (JSONArray) value);
            return;
        }
        if (!(value instanceof String)) return;
        String raw = ((String) value).trim();
        if (raw.isEmpty() || raw.length() > 32768) return;
        try {
            if (raw.startsWith("{")) {
                copyHeaderObject(target, new JSONObject(raw));
                return;
            }
            if (raw.startsWith("[")) {
                copyHeaderArray(target, new JSONArray(raw));
                return;
            }
        } catch (JSONException ignored) { }
        for (String line : raw.split("\\r?\\n")) {
            int separator = line.indexOf(':');
            if (separator <= 0) continue;
            putHeader(target, line.substring(0, separator).trim(),
                    line.substring(separator + 1).trim());
        }
    }

    private static void copyCookieValue(Map<String, String> target, Object value) {
        if (value instanceof String) {
            putHeader(target, "Cookie", value);
            return;
        }
        if (!(value instanceof JSONObject)) return;
        JSONObject cookies = (JSONObject) value;
        JSONArray names = cookies.names();
        if (names == null) return;
        List<String> cookieNames = new ArrayList<>();
        for (int i = 0; i < names.length(); i++) cookieNames.add(names.optString(i, ""));
        Collections.sort(cookieNames);
        StringBuilder header = new StringBuilder();
        for (String name : cookieNames) {
            if (header.length() >= 8192) break;
            Object rawValue = cookies.opt(name);
            if (!name.matches("[A-Za-z0-9._-]{1,128}") || !(rawValue instanceof String)) continue;
            String cookieValue = ((String) rawValue).trim();
            if (cookieValue.isEmpty() || cookieValue.contains("\\r")
                    || cookieValue.contains("\\n")) continue;
            if (header.length() > 0) header.append("; ");
            header.append(name).append('=').append(cookieValue);
        }
        if (header.length() > 0) putHeader(target, "Cookie", header.toString());
    }

    private static void copyNestedHeaderArrays(Map<String, String> target, JSONArray source, int depth) {
        if (source == null || depth > 3 || target.size() >= 16) return;
        for (int i = 0; i < source.length() && target.size() < 16; i++) {
            Object value = source.opt(i);
            if (value instanceof JSONObject) {
                copyHeaderContainers(target, (JSONObject) value, depth + 1);
            } else if (value instanceof JSONArray) {
                copyNestedHeaderArrays(target, (JSONArray) value, depth + 1);
            }
        }
    }

    private static void copyHeaderObject(Map<String, String> target, JSONObject source) {
        if (source == null || target.size() >= 16) return;
        JSONArray names = source.names();
        if (names == null) return;
        for (int i = 0; i < names.length() && target.size() < 16; i++) {
            String name = names.optString(i, "");
            putHeader(target, name, source.opt(name));
        }
    }

    /** Supports WVC's [name,value,name,value] form and arrays of {name,value}. */
    private static void copyHeaderArray(Map<String, String> target, JSONArray source) {
        if (source == null || target.size() >= 16) return;
        if (source.length() > 0 && source.opt(0) instanceof JSONObject) {
            for (int i = 0; i < source.length() && target.size() < 16; i++) {
                JSONObject pair = source.optJSONObject(i);
                if (pair == null) continue;
                String name = pair.optString("name", pair.optString("key", ""));
                Object value = pair.has("value") ? pair.opt("value") : pair.opt("headerValue");
                putHeader(target, name, value);
            }
            return;
        }
        for (int i = 0; i + 1 < source.length() && target.size() < 16; i += 2) {
            putHeader(target, source.optString(i, ""), source.opt(i + 1));
        }
    }

    private static void putHeader(Map<String, String> target, String rawName, Object rawValue) {
        if (target.size() >= 16 || rawName == null || !(rawValue instanceof String)) return;
        String canonical = canonicalRequestHeader(rawName.trim());
        String value = ((String) rawValue).trim();
        if (canonical.isEmpty() || value.isEmpty() || value.length() > 8192
                || value.contains(String.valueOf((char) 13))
                || value.contains(String.valueOf((char) 10))) return;
        if ("Origin".equals(canonical)) {
            try {
                java.net.URI origin = java.net.URI.create(value);
                String scheme = origin.getScheme();
                if (origin.getHost() == null || scheme == null
                        || !("http".equalsIgnoreCase(scheme)
                        || "https".equalsIgnoreCase(scheme))) return;
                value = scheme.toLowerCase(Locale.US) + "://" + origin.getRawAuthority();
            } catch (RuntimeException invalidOrigin) {
                return;
            }
        }
        target.put(canonical, value);
    }

    static String extractFallbackPageUrl(JSONObject request, JSONObject media,
                                          String contentUrl, Map<String, String> headers) {
        String page = findPageUrl(request, 0);
        if (page.isEmpty()) page = findPageUrl(media, 0);
        if (page.isEmpty() && headers != null) {
            String referer = headers.get("Referer");
            if (isHttpUrl(referer)) page = referer;
        }
        if (!isHttpUrl(page) || page.equalsIgnoreCase(contentUrl)) return "";
        return page;
    }

    private static String findPageUrl(JSONObject source, int depth) {
        if (source == null || depth > 5) return "";
        String[] preferredKeys = {
                "pageUrl", "page_url", "webPageUrl", "web_page_url",
                "sourcePageUrl", "source_page_url", "sourcePage",
                "originalPageUrl", "original_page_url", "watchPageUrl",
                "currentPageUrl", "landingPageUrl", "siteUrl", "webUrl",
                "watchUrl", "websiteUrl", "sourceUrl", "source_url",
                "originalUrl", "original_url", "originUrl", "referrer", "referer"
        };
        JSONArray names = source.names();
        if (names == null) return "";
        for (String key : preferredKeys) {
            for (int i = 0; i < names.length(); i++) {
                String actual = names.optString(i, "");
                if (!actual.equalsIgnoreCase(key)) continue;
                Object raw = source.opt(actual);
                if (raw instanceof String && isHttpUrl((String) raw)) return ((String) raw).trim();
            }
        }
        for (int i = 0; i < names.length(); i++) {
            Object value = source.opt(names.optString(i, ""));
            if (value instanceof JSONObject) {
                String nested = findPageUrl((JSONObject) value, depth + 1);
                if (!nested.isEmpty()) return nested;
            }
            if (value instanceof JSONArray) {
                JSONArray array = (JSONArray) value;
                for (int j = 0; j < array.length(); j++) {
                    JSONObject nestedObject = array.optJSONObject(j);
                    String nested = findPageUrl(nestedObject, depth + 1);
                    if (!nested.isEmpty()) return nested;
                }
            }
        }
        return "";
    }

    static boolean isHttpUrl(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        try {
            java.net.URI uri = java.net.URI.create(value.trim());
            return uri.getHost() != null && uri.getScheme() != null
                    && ("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static String canonicalRequestHeader(String name) {
        switch (name.toLowerCase(Locale.US)) {
            case "accept": return "Accept";
            case "accept-language": return "Accept-Language";
            case "authorization": return "Authorization";
            case "cookie": return "Cookie";
            case "origin": return "Origin";
            case "referer": return "Referer";
            case "user-agent": return "User-Agent";
            default: return "";
        }
    }

    private void playPause(String senderId, int requestId, boolean play, List<Outbound> output) {
        if (!active) {
            output.add(Outbound.to(senderId, simple("INVALID_PLAYER_STATE", requestId)));
            return;
        }
        if ((player.getSupportedCommands() & PlaybackEngine.COMMAND_PLAY_PAUSE) == 0) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
            return;
        }
        if (!play && !prepared) {
            output.add(Outbound.to(senderId, status(requestId, true)));
            return;
        }
        try {
            if (play) player.play(); else player.pause();
            autoplay = play;
            if (prepared) state = play ? State.PLAYING : State.PAUSED;
            changed(senderId, requestId, output);
        } catch (RuntimeException failure) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
        }
    }

    private void seek(String senderId, int requestId, JSONObject request, List<Outbound> output) {
        if (!active) {
            output.add(Outbound.to(senderId, simple("INVALID_PLAYER_STATE", requestId)));
            return;
        }
        if ((player.getSupportedCommands() & PlaybackEngine.COMMAND_SEEK) == 0) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
            return;
        }
        double seconds = request.optDouble("currentTime", Double.NaN);
        if (Double.isNaN(seconds) || Double.isInfinite(seconds)) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
            return;
        }
        long target = secondsToMs(Math.max(0.0d, seconds));
        long duration = player.getDurationMs();
        if (duration >= 0L) target = Math.min(target, duration);
        String resume = request.optString("resumeState", "");
        Boolean resumePlaying = "PLAYBACK_START".equals(resume) ? Boolean.TRUE
                : "PLAYBACK_PAUSE".equals(resume) ? Boolean.FALSE : null;
        try {
            player.seekTo(target);
            if (resumePlaying != null) {
                if (resumePlaying) player.play(); else player.pause();
                autoplay = resumePlaying;
                if (prepared) state = resumePlaying ? State.PLAYING : State.PAUSED;
            }
            positionOverrideMs = target;
            pendingStartMs = 0L;
            changed(senderId, requestId, output);
        } catch (RuntimeException failure) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
        }
    }

    private void setVolume(String senderId, int requestId, JSONObject request, List<Outbound> output) {
        if (!active) {
            output.add(Outbound.to(senderId, simple("INVALID_PLAYER_STATE", requestId)));
            return;
        }
        JSONObject volumeObject = request.optJSONObject("volume");
        boolean changed = false;
        if (volumeObject != null && volumeObject.has("level")) {
            if ((player.getSupportedCommands() & PlaybackEngine.COMMAND_SET_VOLUME) == 0) {
                output.add(Outbound.to(senderId, invalidRequest(requestId)));
                return;
            }
            double value = volumeObject.optDouble("level", Double.NaN);
            if (Double.isNaN(value) || Double.isInfinite(value)) {
                output.add(Outbound.to(senderId, invalidRequest(requestId)));
                return;
            }
            try {
                volume = (float) Math.max(0.0d, Math.min(1.0d, value));
                player.setVolume(volume);
                changed = true;
            } catch (RuntimeException failure) {
                output.add(Outbound.to(senderId, invalidRequest(requestId)));
                return;
            }
        }
        if (volumeObject != null && volumeObject.has("muted")) {
            if ((player.getSupportedCommands() & PlaybackEngine.COMMAND_SET_MUTED) == 0) {
                output.add(Outbound.to(senderId, invalidRequest(requestId)));
                return;
            }
            try {
                muted = volumeObject.optBoolean("muted", false);
                player.setMuted(muted);
                changed = true;
            } catch (RuntimeException failure) {
                output.add(Outbound.to(senderId, invalidRequest(requestId)));
                return;
            }
        }
        if (changed) changed(senderId, requestId, output);
        else output.add(Outbound.to(senderId, invalidRequest(requestId)));
    }

    private void setPlaybackRate(String senderId, int requestId, JSONObject request, List<Outbound> output) {
        if (!active) {
            output.add(Outbound.to(senderId, simple("INVALID_PLAYER_STATE", requestId)));
            return;
        }
        if ((player.getSupportedCommands() & PlaybackEngine.COMMAND_SET_RATE) == 0) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
            return;
        }
        double requested = request.optDouble("playbackRate", Double.NaN);
        if (Double.isNaN(requested) || Double.isInfinite(requested)) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
            return;
        }
        playbackRate = (float) Math.max(0.25d, Math.min(4.0d, requested));
        try {
            player.setPlaybackRate(playbackRate);
            changed(senderId, requestId, output);
        } catch (RuntimeException failure) {
            output.add(Outbound.to(senderId, invalidRequest(requestId)));
        }
    }

    private void stop(String senderId, int requestId, List<Outbound> output) {
        if (!active) {
            output.add(Outbound.to(senderId, simple("INVALID_PLAYER_STATE", requestId)));
            return;
        }
        rememberPosition();
        safeStop();
        endSession("CANCELLED");
        output.add(Outbound.to(senderId, status(requestId, true)));
        output.add(Outbound.broadcast(senderId, status(0, true)));
    }

    public synchronized List<Outbound> onPlaybackStateChanged(PlaybackEngine.State playbackState, String error) {
        List<Outbound> output = new ArrayList<>();
        if (!active) return output;

        switch (playbackState) {
            case READY:
                boolean wasPrepared = prepared;
                prepared = true;
                state = autoplay ? State.PLAYING : State.PAUSED;
                if (!wasPrepared && pendingStartMs > 0L) attemptInitialSeek();
                if (emitStateEvents && (!wasPrepared || state != State.BUFFERING)) {
                    output.add(Outbound.everyone(status(0, true)));
                }
                break;
            case PAUSED:
                boolean wasPreparedBeforePause = prepared;
                boolean wasPaused = state == State.PAUSED;
                prepared = true;
                state = State.PAUSED;
                if (!wasPreparedBeforePause && pendingStartMs > 0L) attemptInitialSeek();
                if (emitStateEvents && (!wasPreparedBeforePause || !wasPaused)) {
                    output.add(Outbound.everyone(status(0, true)));
                }
                break;
            case BUFFERING:
                if (state != State.BUFFERING) {
                    state = State.BUFFERING;
                    bufferingStartedAt = clock.nowMs();
                    if (emitStateEvents) output.add(Outbound.everyone(status(0, true)));
                }
                break;
            case ENDED:
                rememberPosition();
                endSession("FINISHED");
                if (emitStateEvents) output.add(Outbound.everyone(status(0, true)));
                break;
            case ERROR:
                if (!prepared) output.add(Outbound.to(loadSender, simple("LOAD_FAILED", loadRequestId)));
                rememberPosition();
                endSession("ERROR");
                output.add(Outbound.everyone(status(0, true)));
                break;
            case IDLE:
            default:
                break;
        }
        return output;
    }

    public synchronized List<Outbound> tick() {
        List<Outbound> output = new ArrayList<>();
        if (!active) return output;

        if (prepared && pendingStartMs > 0L && (state == State.PLAYING || state == State.PAUSED)) {
            long position = player.getPositionMs();
            if (position >= Math.max(0L, pendingStartMs - 2_000L) || startSeekAttempts >= 10) {
                pendingStartMs = 0L;
            } else {
                attemptInitialSeek();
            }
        }

        if (state == State.BUFFERING && clock.nowMs() - bufferingStartedAt >= BUFFERING_TIMEOUT_MS) {
            if (!prepared) output.add(Outbound.to(loadSender, simple("LOAD_FAILED", loadRequestId)));
            safeStop();
            endSession("ERROR");
            output.add(Outbound.everyone(status(0, true)));
        } else if (state == State.PLAYING) {
            positionOverrideMs = null;
            if (emitStateEvents) output.add(Outbound.everyone(status(0, true)));
        }
        return output;
    }

    /** True only for the sender that issued the active media LOAD. */
    public synchronized boolean isActiveSessionSender(String senderId) {
        return active && senderId != null && !senderId.isEmpty()
                && senderId.equals(loadSender);
    }

    /**
     * A Cast sender disappearing ends the session it initiated. Ignore disconnects
     * from unrelated senders so a second phone cannot stop someone else's playback.
     */
    public synchronized boolean onSenderDisconnected(String senderId) {
        if (!active || senderId == null || senderId.isEmpty()
                || !senderId.equals(loadSender)) return false;
        rememberPosition();
        safeStop();
        endSession("CANCELLED");
        loadSender = "";
        return true;
    }

    public synchronized List<Outbound> onSessionClosed() {
        List<Outbound> output = new ArrayList<>();
        if (!active) return output;
        rememberPosition();
        safeStop();
        endSession("CANCELLED");
        // A locally closed TV surface still has to publish its final Cast state.
        // Keep the last media descriptor in the IDLE status, as Cast senders expect.
        output.add(Outbound.everyone(status(0, true)));
        return output;
    }

    private void attemptInitialSeek() {
        long position = player.getPositionMs();
        if (position >= Math.max(0L, pendingStartMs - 2_000L)) {
            pendingStartMs = 0L;
            return;
        }
        startSeekAttempts++;
        try {
            player.seekTo(pendingStartMs);
        } catch (RuntimeException ignored) {
            // Playback may not have a seekable timeline yet; tick() retries a bounded number of times.
        }
    }

    private void rememberPosition() {
        long position = player.getPositionMs();
        if (position > 0L) lastPositionMs = position;
    }

    private void safeStop() {
        try { player.stop(); } catch (RuntimeException ignored) { }
    }

    private void endSession(String reason) {
        state = State.IDLE;
        idleReason = reason;
        active = false;
        prepared = false;
        positionOverrideMs = null;
        pendingStartMs = 0L;
    }

    private void changed(String senderId, int requestId, List<Outbound> output) {
        output.add(Outbound.to(senderId, status(requestId, true)));
        output.add(Outbound.broadcast(senderId, status(0, true)));
    }

    private String status(int requestId, boolean includeSession) {
        try {
            JSONObject response = new JSONObject();
            response.put("type", "MEDIA_STATUS");
            response.put("requestId", requestId);
            JSONArray entries = new JSONArray();
            if (includeSession && media != null && media.length() > 0) entries.put(statusEntry());
            response.put("status", entries);
            return response.toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private JSONObject statusEntry() throws JSONException {
        JSONObject entry = new JSONObject();
        entry.put("mediaSessionId", mediaSessionId);
        entry.put("playbackRate", playbackRate);
        entry.put("playerState", state.name());
        long current = positionOverrideMs != null ? positionOverrideMs : currentPosition();
        if (pendingStartMs > 0L && current < pendingStartMs - 2_000L) current = pendingStartMs;
        if (state == State.IDLE) current = lastPositionMs;
        else lastPositionMs = current;
        entry.put("currentTime", round3(current / 1000.0d));
        entry.put("supportedMediaCommands", player.getSupportedCommands());

        JSONObject volumeObject = new JSONObject();
        volumeObject.put("level", volume);
        volumeObject.put("muted", muted);
        entry.put("volume", volumeObject);

        JSONObject mediaCopy = deepCopy(media);
        long duration = player.getDurationMs();
        if (duration > 0L) mediaCopy.put("duration", duration / 1000.0d);
        entry.put("media", mediaCopy);
        entry.put("activeTrackIds", new JSONArray());
        if (state == State.IDLE) entry.put("idleReason", idleReason);
        return entry;
    }

    private long currentPosition() {
        try { return Math.max(0L, player.getPositionMs()); }
        catch (RuntimeException ignored) { return 0L; }
    }

    private static JSONObject deepCopy(JSONObject source) {
        try { return new JSONObject(source.toString()); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static long secondsToMs(double seconds) {
        if (seconds <= 0.0d) return 0L;
        double millis = seconds * 1000.0d;
        return millis >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) millis;
    }

    private static double round3(double value) {
        return Math.round(value * 1000.0d) / 1000.0d;
    }

    private static String queueIds(int requestId) {
        try {
            return new JSONObject().put("type", "QUEUE_IDS")
                    .put("requestId", requestId)
                    .put("itemIds", new JSONArray()).toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String invalidRequest(int requestId) {
        try {
            return new JSONObject().put("type", "INVALID_REQUEST")
                    .put("requestId", requestId).put("reason", "INVALID_COMMAND").toString();
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String loadFailed(int requestId, String reason) {
        try {
            return new JSONObject().put("type", "LOAD_FAILED")
                    .put("requestId", requestId).put("reason", reason).toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String simple(String type, int requestId) {
        try {
            return new JSONObject().put("type", type).put("requestId", requestId).toString();
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
}
