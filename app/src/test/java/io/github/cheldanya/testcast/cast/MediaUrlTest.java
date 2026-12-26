package io.github.cheldanya.testcast.cast;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import static org.junit.Assert.assertEquals;

public final class MediaUrlTest {
    @Test
    public void selectsFirstUrlFromPipeSeparatedFallbacks() {
        assertEquals("https://cdn-a.example/video.mp4",
                MediaUrl.first("https://cdn-a.example/video.mp4 | https://cdn-b.example/video.mp4"));
    }

    @Test
    public void selectsFirstUrlFromOrSeparatedFallbacks() {
        assertEquals("http://192.168.1.5:8080/movie",
                MediaUrl.first("http://192.168.1.5:8080/movie or https://backup.example/movie"));
    }

    @Test
    public void supportsEncodedSeparators() {
        assertEquals("https://first.example/live.m3u8",
                MediaUrl.first("https://first.example/live.m3u8%20or%20https://second.example/live.m3u8"));
    }

    @Test
    public void leavesSingleUrlUntouched() {
        String url = "https://media.example/video.mp4?token=a%2Fb%3D";
        assertEquals(url, MediaUrl.first(url));
    }

    @Test
    public void preservesEmbeddedUrlsWithoutAlternativeSeparator() {
        String url = "https://gateway.example/play?redirect=https://cdn.example/video.mp4";
        assertEquals(url, MediaUrl.first(url));
    }

    @Test
    public void ignoresVlcMatroskaAudioLabelForExtensionlessMp4Endpoint() {
        assertEquals("", MediaUrl.playbackMimeType(
                "http://192.168.0.117:8010", "audio/x-matroska"));
    }

    @Test
    public void urlExtensionOverridesMisleadingDeclaredMime() {
        assertEquals("video/mp4", MediaUrl.playbackMimeType(
                "http://192.168.0.117:8010/movie.mp4", "audio/x-matroska"));
    }

    @Test
    public void recognizesHlsAndDashFromUrl() {
        assertEquals("application/x-mpegURL",
                MediaUrl.playbackMimeType("https://cdn.example/live.m3u8", ""));
        assertEquals("application/dash+xml",
                MediaUrl.playbackMimeType("https://cdn.example/manifest.mpd", ""));
        assertEquals("application/vnd.ms-sstr+xml",
                MediaUrl.playbackMimeType("https://cdn.example/channel.ism/Manifest", ""));
    }

    @Test
    public void recognizesUppercaseM3u8PathsWithQueryTokens() {
        String url = "https://cdn.example/Live/MASTER.M3U8?token=abc%2F123";
        assertEquals("application/x-mpegURL", MediaUrl.playbackMimeType(url, ""));
        assertEquals(MediaUrl.Handler.HLS, MediaUrl.handler(url, "text/plain"));
    }

    @Test
    public void normalizesCommonHlsMimeAliasesToCanonicalPlaylistType() {
        assertTrue(MediaUrl.isHlsMime("application/x-mpegURL"));
        assertTrue(MediaUrl.isHlsMime("application/x-mpegurl; charset=utf-8"));
        assertTrue(MediaUrl.isHlsMime("audio/mpegurl"));
        assertEquals("application/x-mpegURL",
                MediaUrl.playbackMimeType("https://cdn.example/playlist", "application/x-mpegURL"));
        assertEquals(MediaUrl.Handler.HLS,
                MediaUrl.handler("https://cdn.example/playlist", "audio/x-mpegurl"));
    }

    @Test
    public void classifiesMediaAndWebPageHandlers() {
        assertEquals(MediaUrl.Handler.HLS,
                MediaUrl.handler("https://cdn.example/live.m3u8", ""));
        assertEquals(MediaUrl.Handler.DASH,
                MediaUrl.handler("https://cdn.example/manifest.mpd", ""));
        assertEquals(MediaUrl.Handler.SMOOTH_STREAMING,
                MediaUrl.handler("https://cdn.example/channel.ism/Manifest", ""));
        assertEquals(MediaUrl.Handler.SMOOTH_STREAMING,
                MediaUrl.handler("https://cdn.example/channel", "application/vnd.ms-sstr+xml"));
        assertEquals(MediaUrl.Handler.VIDEO,
                MediaUrl.handler("https://cdn.example/movie.mp4", ""));
        assertEquals(MediaUrl.Handler.AUDIO,
                MediaUrl.handler("https://cdn.example/song.mp3", ""));
        assertEquals(MediaUrl.Handler.WEB_PAGE,
                MediaUrl.handler("https://site.example/watch", "text/html; charset=utf-8"));
        assertEquals(MediaUrl.Handler.UNKNOWN,
                MediaUrl.handler("https://cdn.example/stream", ""));
    }

    @Test
    public void identifiesYouTubePagesForDialRouting() {
        assertTrue(MediaUrl.isYouTubePage("https://www.youtube.com/watch?v=abc"));
        assertTrue(MediaUrl.isYouTubePage("https://youtu.be/abc"));
        assertTrue(MediaUrl.isYouTubePage("https://www.youtube-nocookie.com/embed/abc"));
        assertFalse(MediaUrl.isYouTubePage("https://r1---sn.googlevideo.com/video.mp4"));
        assertFalse(MediaUrl.isYouTubePage("https://example.com/watch"));
    }

    @Test
    public void extractsPlayableUrlFromJsonContentDescriptor() {
        String descriptor = "{\"content\":{\"streamUrl\":\"https://cdn.example/master.m3u8\"}}";
        assertEquals("https://cdn.example/master.m3u8", MediaUrl.extractHttpUrl(descriptor));
    }

    @Test
    public void detectsYouTubeUrlNestedInJsonContentDescriptor() {
        String descriptor = "{\"data\":{\"url\":\"https://www.youtube.com/watch?v=abc\"}}";
        assertTrue(MediaUrl.containsYouTubePage(descriptor));
    }

    @Test
    public void ignoresNonJsonAndNonHttpContentIds() {
        assertEquals("", MediaUrl.extractHttpUrl("opaque-cast-content-id"));
        assertFalse(MediaUrl.containsYouTubePage("opaque-cast-content-id"));
    }

    @Test
    public void recognizesJsonMimeWrappers() {
        assertTrue(MediaUrl.isJsonMime("application/json; charset=utf-8"));
        assertTrue(MediaUrl.isJsonMime("application/vnd.example+json"));
        assertFalse(MediaUrl.isJsonMime("video/mp4"));
    }

    @Test
    public void preservesReliableDeclaredMimeWhenUrlHasNoExtension() {
        assertEquals("video/mp4", MediaUrl.playbackMimeType(
                "http://192.168.0.117:8010", "video/mp4; codecs=avc1"));
    }
}
