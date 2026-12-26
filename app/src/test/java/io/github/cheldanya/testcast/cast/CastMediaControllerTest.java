package io.github.cheldanya.testcast.cast;

import io.github.cheldanya.testcast.playback.PlaybackEngine;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;

import static org.junit.Assert.*;

public class CastMediaControllerTest {
    @Test
    public void loadCreatesBufferingSessionAndRepliesToSender() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player, true, () -> 1000L);

        List<CastMediaController.Outbound> result = controller.handle("sender-1",
                "{\"type\":\"LOAD\",\"requestId\":7,\"autoplay\":true,\"currentTime\":12,"
                        + "\"media\":{\"contentId\":\"https://media.example/video.mp4\",\"contentType\":\"video/mp4\"}}");

        assertEquals(2, result.size());
        assertEquals("sender-1", result.get(0).recipient);
        assertEquals("https://media.example/video.mp4", player.loadedUrl);
        assertEquals(12_000L, player.startPositionMs);

        JSONObject response = new JSONObject(result.get(0).payload);
        assertEquals("MEDIA_STATUS", response.getString("type"));
        JSONArray status = response.getJSONArray("status");
        assertEquals(1, status.length());
        assertEquals("BUFFERING", status.getJSONObject(0).getString("playerState"));
        assertEquals(7, response.getInt("requestId"));
    }

    @Test
    public void exactDuplicateLoadRetryIsAcknowledgedWithoutReloadingPlayer() throws Exception {
        FakePlayback player = new FakePlayback();
        long[] now = {10_000L};
        CastMediaController controller = new CastMediaController(player, true, () -> now[0]);
        String request = new JSONObject().put("type", "LOAD")
                .put("requestId", 1).put("autoplay", true).put("currentTime", 12)
                .put("media", new JSONObject()
                        .put("contentId", "https://media.example/video.mp4")
                        .put("contentType", "video/mp4")).toString();

        controller.handle("sender-1", request);
        now[0] += 69L;
        JSONObject retry = new JSONObject(request).put("requestId", 2);
        List<CastMediaController.Outbound> result =
                controller.handle("sender-1", retry.toString());

        assertEquals(1, player.loadCalls);
        assertEquals(1, result.size());
        JSONObject response = new JSONObject(result.get(0).payload);
        assertEquals("MEDIA_STATUS", response.getString("type"));
        assertEquals(2, response.getInt("requestId"));
        assertEquals(12_000L, player.startPositionMs);
    }

    @Test
    public void loadExtractsUrlFromJsonContentIdAndIgnoresWrapperMime() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        JSONObject descriptor = new JSONObject().put("streamUrl",
                "https://cdn.example/master.m3u8");
        JSONObject media = new JSONObject().put("contentId", descriptor.toString())
                .put("contentType", "application/json");
        String payload = new JSONObject().put("type", "LOAD").put("requestId", 71)
                .put("media", media).toString();

        controller.handle("sender-json", payload);

        assertEquals("https://cdn.example/master.m3u8", player.loadedUrl);
        assertEquals("application/x-mpegURL", player.loadedMimeType);
    }

    @Test
    public void loadForwardsAllowlistedRequestHeadersFromMediaCustomData() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        JSONObject headers = new JSONObject()
                .put("Referer", "https://www.example.org/watch")
                .put("Cookie", "session=private-value")
                .put("User-Agent", "Mozilla/5.0")
                .put("Accept", "video/*\r\nInjected: yes")
                .put("X-Unsafe", "must-not-forward");
        JSONObject media = new JSONObject()
                .put("contentId", "https://cdn.example/video.mp4")
                .put("contentType", "video/mp4")
                .put("customData", new JSONObject().put("headers", headers));
        String request = new JSONObject().put("type", "LOAD")
                .put("requestId", 73).put("media", media).toString();

        controller.handle("sender-headers", request);

        assertEquals("https://www.example.org/watch", player.loadedHeaders.get("Referer"));
        assertEquals("session=private-value", player.loadedHeaders.get("Cookie"));
        assertEquals("Mozilla/5.0", player.loadedHeaders.get("User-Agent"));
        assertFalse(player.loadedHeaders.containsKey("X-Unsafe"));
        assertFalse(player.loadedHeaders.containsKey("Accept"));
    }

    @Test
    public void loadAcceptsSerializedHeadersAndCookieMap() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        JSONObject requestHeaders = new JSONObject()
                .put("User-Agent", "Sender-UA")
                .put("Referer", "https://site.example/watch")
                .put("Origin", "https://site.example");
        JSONObject customData = new JSONObject()
                .put("request_headers", requestHeaders.toString())
                .put("cookies", new JSONObject().put("session", "abc").put("token", "xyz"))
                .put("originalPageUrl", "https://site.example/watch");
        JSONObject media = new JSONObject().put("contentId", "https://cdn.example/stream.m3u8")
                .put("customData", customData);
        controller.handle("sender-context", new JSONObject().put("type", "LOAD")
                .put("requestId", 77).put("media", media).toString());

        assertEquals("Sender-UA", player.loadedHeaders.get("User-Agent"));
        assertEquals("https://site.example/watch", player.fallbackPageUrl);
        assertEquals("https://site.example/watch", player.cookieScopeUrl);
        assertEquals("https://site.example/watch", player.loadedHeaders.get("Referer"));
        assertEquals("https://site.example", player.loadedHeaders.get("Origin"));
        assertEquals("session=abc; token=xyz", player.loadedHeaders.get("Cookie"));
    }

    @Test
    public void loadAcceptsDirectUserAgentAndCookieHeaderAliases() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        JSONObject customData = new JSONObject()
                .put("userAgent", "WVC-Sender-UA")
                .put("cookieHeader", "sid=abc; token=xyz")
                .put("pageUrl", "https://site.example/watch");
        JSONObject media = new JSONObject().put("contentId", "https://cdn.example/stream.m3u8")
                .put("customData", customData);
        controller.handle("sender-aliases", new JSONObject().put("type", "LOAD")
                .put("requestId", 78).put("media", media).toString());

        assertEquals("WVC-Sender-UA", player.loadedHeaders.get("User-Agent"));
        assertEquals("sid=abc; token=xyz", player.loadedHeaders.get("Cookie"));
        assertEquals("https://site.example/watch", player.fallbackPageUrl);
    }

    @Test
    public void loadAcceptsWvcHeaderNameValueArrayAndSourcePageFallback() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        JSONObject media = new JSONObject()
                .put("contentId", "https://cdn.example/video.mp4")
                .put("contentType", "video/mp4")
                .put("customData", new JSONObject()
                        .put("pageUrl", "https://www.example.org/watch/123")
                        .put("headers", new JSONArray()
                                .put("Referer").put("https://www.example.org/watch/123")
                                .put("Cookie").put("session=abc; token=xyz")
                                .put("User-Agent").put("Mozilla/5.0 Sender")));
        String request = new JSONObject().put("type", "LOAD")
                .put("requestId", 74).put("media", media).toString();
        controller.handle("sender-wvc", request);
        assertEquals("https://www.example.org/watch/123", player.fallbackPageUrl);
        assertEquals("https://www.example.org/watch/123", player.cookieScopeUrl);
        assertEquals("https://www.example.org/watch/123", player.loadedHeaders.get("Referer"));
        assertEquals("session=abc; token=xyz", player.loadedHeaders.get("Cookie"));
        assertEquals("Mozilla/5.0 Sender", player.loadedHeaders.get("User-Agent"));
    }

    @Test
    public void loadAcceptsWvcAndroidMediaHttpHeadersBundleKey() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        JSONObject media = new JSONObject()
                .put("contentId", "https://cdn.example/stream.m3u8")
                .put("contentType", "application/vnd.apple.mpegurl")
                .put("customData", new JSONObject()
                        .put("android.media.intent.extra.HTTP_HEADERS", new JSONArray()
                                .put("Referer").put("https://site.example/watch/5")
                                .put("Cookie").put("session=abc")));
        controller.handle("sender-wvc", new JSONObject().put("type", "LOAD")
                .put("requestId", 76).put("media", media).toString());
        assertEquals("https://site.example/watch/5", player.fallbackPageUrl);
        assertEquals("https://site.example/watch/5", player.cookieScopeUrl);
        assertEquals("session=abc", player.loadedHeaders.get("Cookie"));
        assertEquals("https://site.example/watch/5", player.loadedHeaders.get("Referer"));
    }

    @Test
    public void htmlContentIdIsPassedToPlaybackAsAFullPage() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        JSONObject media = new JSONObject()
                .put("contentId", "https://example.org/watch")
                .put("contentType", "text/html");
        String request = new JSONObject().put("type", "LOAD")
                .put("requestId", 75).put("media", media).toString();
        controller.handle("sender-page", request);
        assertEquals("https://example.org/watch", player.loadedUrl);
        assertEquals("text/html", player.loadedMimeType);
    }

    @Test
    public void youtubeUrlNestedInJsonContentIdIsReservedForDial() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        JSONObject descriptor = new JSONObject().put("data",
                new JSONObject().put("url", "https://www.youtube.com/watch?v=abc"));
        JSONObject media = new JSONObject().put("contentId", descriptor.toString())
                .put("contentType", "application/json");
        String payload = new JSONObject().put("type", "LOAD").put("requestId", 72)
                .put("media", media).toString();

        List<CastMediaController.Outbound> result = controller.handle("sender-json", payload);

        assertEquals("LOAD_FAILED", new JSONObject(result.get(0).payload).getString("type"));
        assertNull(player.loadedUrl);
    }

    @Test
    public void acknowledgesQueueAndTrackInfoRequestsFromCastSenders() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        controller.handle("sender-queue", loadRequest());

        List<CastMediaController.Outbound> queue = controller.handle("sender-queue",
                new JSONObject().put("type", "QUEUE_GET_ITEM_IDS")
                        .put("requestId", 81).toString());
        JSONObject queueReply = new JSONObject(queue.get(0).payload);
        assertEquals("QUEUE_IDS", queueReply.getString("type"));
        assertEquals(81, queueReply.getInt("requestId"));
        assertEquals(0, queueReply.getJSONArray("itemIds").length());

        List<CastMediaController.Outbound> tracks = controller.handle("sender-queue",
                new JSONObject().put("type", "EDIT_TRACKS_INFO")
                        .put("requestId", 82).toString());
        JSONObject tracksReply = new JSONObject(tracks.get(0).payload);
        assertEquals("MEDIA_STATUS", tracksReply.getString("type"));
        assertEquals(82, tracksReply.getInt("requestId"));
    }

    @Test
    public void bufferingLoadFailsAtTwentySecondsNotBefore() throws Exception {
        FakePlayback player = new FakePlayback();
        long[] now = {1_000L};
        CastMediaController controller = new CastMediaController(player, true, () -> now[0]);
        controller.handle("sender-timeout", loadRequest());

        now[0] = 20_999L;
        assertTrue(controller.tick().isEmpty());

        now[0] = 21_000L;
        List<CastMediaController.Outbound> result = controller.tick();
        assertFalse(result.isEmpty());
        assertEquals("LOAD_FAILED", new JSONObject(result.get(0).payload).getString("type"));
        assertFalse(controller.isActive());
    }

    @Test
    public void youtubePageLoadIsRejectedByCastAndReservedForDial() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        List<CastMediaController.Outbound> result = controller.handle("sender-yt",
                "{\"type\":\"LOAD\",\"requestId\":19,\"media\":{"
                        + "\"contentId\":\"https://www.youtube.com/watch?v=abc\"}}");

        assertEquals(1, result.size());
        JSONObject response = new JSONObject(result.get(0).payload);
        assertEquals("LOAD_FAILED", response.getString("type"));
        assertEquals("YOUTUBE_USES_DIAL", response.getString("reason"));
        assertNull(player.loadedUrl);
    }

    @Test
    public void youtubePageInSecondaryMediaFieldStillUsesDial() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        List<CastMediaController.Outbound> result = controller.handle("sender-yt",
                "{\"type\":\"LOAD\",\"requestId\":20,\"media\":{"
                        + "\"contentUrl\":\"https://cdn.example/video.mp4\","
                        + "\"contentId\":\"https://www.youtube.com/watch?v=abc\"}}");

        assertEquals(1, result.size());
        JSONObject response = new JSONObject(result.get(0).payload);
        assertEquals("LOAD_FAILED", response.getString("type"));
        assertEquals("YOUTUBE_USES_DIAL", response.getString("reason"));
        assertNull(player.loadedUrl);
    }

    @Test
    public void activeMediaSessionRecordsItsOwningSender() {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        controller.handle("phone-a", loadRequest());

        assertTrue(controller.isActiveSessionSender("phone-a"));
        assertFalse(controller.isActiveSessionSender("phone-b"));
        assertFalse(controller.isActiveSessionSender(""));

        controller.handle("phone-a", "{\"type\":\"STOP\",\"requestId\":11}");
        assertFalse(controller.isActiveSessionSender("phone-a"));
    }

    @Test
    public void disconnectingTheSenderThatStartedPlaybackStopsTheSession() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        int[] closeRequests = {0};
        CastSessionRouter router = new CastSessionRouter(controller, () -> closeRequests[0]++);
        JSONObject media = new JSONObject()
                .put("contentId", "https://media.example/video.mp4");
        String load = new JSONObject().put("type", "LOAD")
                .put("requestId", 42).put("autoplay", true).put("media", media).toString();
        router.onEnvelope(new JSONObject().put("namespace", CastMediaController.MEDIA_NAMESPACE)
                .put("senderId", "phone-a").put("data", load).toString());

        assertTrue(controller.isActive());
        assertTrue(player.playing);

        String disconnected = new JSONObject().put("type", "senderdisconnected")
                .put("senderId", "phone-a").toString();
        router.onEnvelope(new JSONObject().put("namespace", CastSessionRouter.SYSTEM_NAMESPACE)
                .put("data", disconnected).toString());

        assertFalse(controller.isActive());
        assertFalse(player.playing);
        assertEquals(1, closeRequests[0]);
    }

    @Test
    public void mediaNamespaceStopStopsPlayerAndClosesPlaybackSurface() throws Exception {
        FakePlayback player = new FakePlayback();
        int[] closeRequests = {0};
        CastSessionRouter router = new CastSessionRouter(
                new CastMediaController(player), () -> closeRequests[0]++);
        JSONObject media = new JSONObject().put("contentId", "https://media.example/video.mp4");
        String load = new JSONObject().put("type", "LOAD")
                .put("requestId", 45).put("autoplay", true).put("media", media).toString();
        router.onEnvelope(new JSONObject().put("namespace", CastMediaController.MEDIA_NAMESPACE)
                .put("senderId", "phone-a").put("data", load).toString());

        String stop = new JSONObject().put("type", "STOP").put("requestId", 46).toString();
        router.onEnvelope(new JSONObject().put("namespace", CastMediaController.MEDIA_NAMESPACE)
                .put("senderId", "phone-a").put("data", stop).toString());

        assertFalse(router.isSessionActive());
        assertFalse(player.playing);
        assertEquals(1, closeRequests[0]);
    }

    @Test
    public void closingRemoteCastSessionReturnsFinalIdleStatusToConnectedSender() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        int[] closeRequests = {0};
        CastSessionRouter router = new CastSessionRouter(controller, () -> closeRequests[0]++);
        JSONObject media = new JSONObject()
                .put("contentId", "https://media.example/video.mp4");
        String load = new JSONObject().put("type", "LOAD")
                .put("requestId", 44).put("autoplay", true).put("media", media).toString();
        router.onEnvelope(new JSONObject().put("namespace", CastMediaController.MEDIA_NAMESPACE)
                .put("senderId", "phone-a").put("data", load).toString());

        List<String> closed = router.closeSession();

        assertFalse(controller.isActive());
        assertFalse(player.playing);
        assertEquals(1, closeRequests[0]);
        assertEquals(1, closed.size());
        JSONObject envelope = new JSONObject(closed.get(0));
        assertEquals("phone-a", envelope.getString("senderId"));
        JSONObject mediaStatus = new JSONObject(envelope.getString("data"));
        assertEquals("MEDIA_STATUS", mediaStatus.getString("type"));
        JSONObject entry = mediaStatus.getJSONArray("status").getJSONObject(0);
        assertEquals("IDLE", entry.getString("playerState"));
        assertEquals("CANCELLED", entry.getString("idleReason"));
        assertTrue(entry.has("mediaSessionId"));
    }

    @Test
    public void disconnectingAnUnrelatedSenderDoesNotStopPlayback() throws Exception {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        CastSessionRouter router = new CastSessionRouter(controller);
        JSONObject media = new JSONObject()
                .put("contentId", "https://media.example/video.mp4");
        String load = new JSONObject().put("type", "LOAD")
                .put("requestId", 43).put("autoplay", true).put("media", media).toString();
        router.onEnvelope(new JSONObject().put("namespace", CastMediaController.MEDIA_NAMESPACE)
                .put("senderId", "phone-a").put("data", load).toString());

        String disconnected = new JSONObject().put("type", "senderdisconnected")
                .put("senderId", "phone-b").toString();
        router.onEnvelope(new JSONObject().put("namespace", CastSessionRouter.SYSTEM_NAMESPACE)
                .put("data", disconnected).toString());

        assertTrue(controller.isActive());
        assertTrue(player.playing);
    }

    @Test
    public void seekIsClampedToKnownDuration() throws Exception {
        FakePlayback player = new FakePlayback();
        player.durationMs = 60_000L;
        CastMediaController controller = new CastMediaController(player);
        controller.handle("sender-1", loadRequest());

        List<CastMediaController.Outbound> result = controller.handle("sender-1",
                "{\"type\":\"SEEK\",\"requestId\":9,\"currentTime\":120}");

        assertEquals(2, result.size());
        assertEquals(60_000L, player.seekPositionMs);
    }

    @Test
    public void commandsWithoutSessionReturnInvalidPlayerState() throws Exception {
        CastMediaController controller = new CastMediaController(new FakePlayback());
        List<CastMediaController.Outbound> result = controller.handle("sender-1",
                "{\"type\":\"PLAY\",\"requestId\":3}");
        assertEquals(1, result.size());
        assertEquals("INVALID_PLAYER_STATE", new JSONObject(result.get(0).payload).getString("type"));
    }

    @Test
    public void playbackRateIsBounded() {
        FakePlayback player = new FakePlayback();
        CastMediaController controller = new CastMediaController(player);
        controller.handle("sender-1", loadRequest());
        controller.handle("sender-1", "{\"type\":\"SET_PLAYBACK_RATE\",\"requestId\":4,\"playbackRate\":9}");
        assertEquals(4.0f, player.playbackRate, 0.0001f);
    }

    @Test
    public void mediaStatusPollIsAnsweredWhileNoSessionIsActive() throws Exception {
        CastSessionRouter router = new CastSessionRouter(
                new CastMediaController(new FakePlayback()));

        List<String> responses = router.onEnvelope(new JSONObject()
                .put("namespace", CastMediaController.MEDIA_NAMESPACE)
                .put("senderId", "phone-idle")
                .put("data", new JSONObject().put("type", "GET_STATUS")
                        .put("requestId", 501).toString()).toString());

        assertEquals(1, responses.size());
        JSONObject envelope = new JSONObject(responses.get(0));
        assertEquals("phone-idle", envelope.getString("senderId"));
        JSONObject reply = new JSONObject(envelope.getString("data"));
        assertEquals("MEDIA_STATUS", reply.getString("type"));
        assertEquals(501, reply.getInt("requestId"));
        assertEquals(0, reply.getJSONArray("status").length());
    }

    @Test
    public void routerFansOutStatusOnlyToConnectedSenders() throws Exception {
        FakePlayback player = new FakePlayback();
        CastSessionRouter router = new CastSessionRouter(new CastMediaController(player));
        router.onEnvelope("{\"namespace\":\"urn:x-cast:com.google.cast.system\",\"data\":"
                + "\"{\\\"type\\\":\\\"senderconnected\\\",\\\"senderId\\\":\\\"sender-a\\\"}\"}");
        router.onEnvelope("{\"namespace\":\"urn:x-cast:com.google.cast.system\",\"data\":"
                + "\"{\\\"type\\\":\\\"senderconnected\\\",\\\"senderId\\\":\\\"sender-b\\\"}\"}");
        List<String> responses = router.onEnvelope("{\"namespace\":\"urn:x-cast:com.google.cast.media\","
                + "\"senderId\":\"sender-a\",\"data\":\"{\\\"type\\\":\\\"LOAD\\\","
                + "\\\"requestId\\\":1,\\\"media\\\":{\\\"contentId\\\":\\\"https://example.test/a.mp4\\\"}}\"}");

        assertEquals(2, responses.size());
        JSONObject direct = new JSONObject(responses.get(0));
        JSONObject broadcast = new JSONObject(responses.get(1));
        assertEquals("sender-a", direct.getString("senderId"));
        assertEquals("sender-b", broadcast.getString("senderId"));
        assertEquals(CastMediaController.MEDIA_NAMESPACE, direct.getString("namespace"));
        assertEquals(CastMediaController.MEDIA_NAMESPACE, broadcast.getString("namespace"));
    }

    @Test
    public void routerAcceptsLoadWithContentUrlWhenContentIdIsEmpty() throws Exception {
        FakePlayback player = new FakePlayback();
        CastSessionRouter router = new CastSessionRouter(new CastMediaController(player));
        JSONObject media = new JSONObject()
                .put("contentUrl", "https://media.example/chrome.mp4");
        String data = new JSONObject()
                .put("type", "LOAD")
                .put("requestId", 2)
                .put("media", media).toString();
        String envelope = new JSONObject()
                .put("namespace", CastMediaController.MEDIA_NAMESPACE)
                .put("senderId", "sender-a")
                .put("data", data).toString();

        List<String> responses = router.onEnvelope(envelope);
        assertEquals(1, responses.size());
        assertEquals("sender-a", new JSONObject(responses.get(0)).getString("senderId"));
        assertEquals("https://media.example/chrome.mp4", player.loadedUrl);
    }

    @Test
    public void emptyLegacyDeviceAuthChallengeHasNoHashAlgorithmField() throws Exception {
        CastProto.Message envelope = CastProto.parse(new byte[]{0x0A, 0x00});
        byte[] challengeBytes = envelope.bytes(1);
        CastProto.Message challenge = challengeBytes.length == 0
                ? CastProto.message() : CastProto.parse(challengeBytes);

        assertFalse(challenge.hasField(3));
        assertEquals(0L, challenge.number(3, 0));
    }

    @Test
    public void explicitSha1IsDistinguishableFromOmittedHashAlgorithm() throws Exception {
        CastProto.Message envelope = CastProto.parse(
                new byte[]{0x0A, 0x02, 0x18, 0x00});
        CastProto.Message challenge = CastProto.parse(envelope.bytes(1));

        assertTrue(challenge.hasField(3));
        assertEquals(0L, challenge.number(3, 1));
    }

    @Test
    public void explicitSha256IsPreserved() throws Exception {
        CastProto.Message envelope = CastProto.parse(
                new byte[]{0x0A, 0x02, 0x18, 0x01});
        CastProto.Message challenge = CastProto.parse(envelope.bytes(1));

        assertTrue(challenge.hasField(3));
        assertEquals(1L, challenge.number(3, 0));
    }

    @Test
    public void pausedBackendStateIsReflectedInCastMediaStatus() throws Exception {
        CastMediaController controller = new CastMediaController(new FakePlayback());
        controller.handle("sender-1", loadRequest());
        controller.onPlaybackStateChanged(PlaybackEngine.State.PAUSED, null);

        List<CastMediaController.Outbound> result = controller.handle("sender-1",
                "{\"type\":\"GET_STATUS\",\"requestId\":15}");
        JSONObject response = new JSONObject(result.get(0).payload);
        assertEquals("PAUSED", response.getJSONArray("status")
                .getJSONObject(0).getString("playerState"));
    }

    private static String loadRequest() {
        return "{\"type\":\"LOAD\",\"requestId\":1,\"media\":{\"contentId\":\"https://example.test/a.mp4\"}}";
    }

    private static final class FakePlayback implements PlaybackEngine {
        String loadedUrl;
        String loadedMimeType;
        int loadCalls;
        long startPositionMs;
        long seekPositionMs;
        long durationMs = 90_000L;
        float playbackRate = 1.0f;
        float volume = 1.0f;
        boolean muted;
        boolean playing;
        Listener listener;
        Map<String, String> loadedHeaders = Collections.emptyMap();
        String fallbackPageUrl = "";
        String cookieScopeUrl = "";

        @Override public void setListener(Listener listener) { this.listener = listener; }
        @Override public void load(String url, String mimeType, long start, boolean autoplay) {
            loadCalls++;
            loadedUrl = url; loadedMimeType = mimeType; startPositionMs = start; playing = autoplay;
        }
        @Override public void load(String url, String mimeType, long start, boolean autoplay,
                                   Map<String, String> headers) {
            loadedHeaders = new LinkedHashMap<>(headers);
            load(url, mimeType, start, autoplay);
        }
        @Override public void load(String url, String mimeType, long start, boolean autoplay,
                                   Map<String, String> headers, String pageUrl, String cookieUrl) {
            loadedHeaders = new LinkedHashMap<>(headers);
            fallbackPageUrl = pageUrl == null ? "" : pageUrl;
            cookieScopeUrl = cookieUrl == null ? "" : cookieUrl;
            load(url, mimeType, start, autoplay);
        }
        @Override public void play() { playing = true; }
        @Override public void pause() { playing = false; }
        @Override public void stop() { playing = false; }
        @Override public void seekTo(long positionMs) { seekPositionMs = positionMs; }
        @Override public void setVolume(float value) { volume = value; }
        @Override public void setMuted(boolean value) { muted = value; }
        @Override public void setPlaybackRate(float value) { playbackRate = value; }
        @Override public long getPositionMs() { return seekPositionMs > 0 ? seekPositionMs : startPositionMs; }
        @Override public long getDurationMs() { return durationMs; }
        @Override public boolean isPlaying() { return playing; }
        @Override public State getState() { return State.BUFFERING; }
        @Override public int getSupportedCommands() {
            return COMMAND_PLAY_PAUSE | COMMAND_SEEK | COMMAND_SET_VOLUME | COMMAND_SET_MUTED | COMMAND_SET_RATE;
        }
        @Override public void release() { }
    }
}
