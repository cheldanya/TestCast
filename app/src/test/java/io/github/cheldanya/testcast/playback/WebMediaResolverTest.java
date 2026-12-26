package io.github.cheldanya.testcast.playback;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Test;

import java.io.IOException;
import java.net.URI;

import static org.junit.Assert.*;

public final class WebMediaResolverTest {
    @Test
    public void resolveFollowsSameOriginIframeAndPreservesReferer() throws Exception {
        MockWebServer server = new MockWebServer();
        try {
            server.start();
            server.enqueue(new MockResponse()
                    .addHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody("<html><iframe src='/embed'></iframe></html>"));
            server.enqueue(new MockResponse()
                    .addHeader("Content-Type", "video/mp4")
                    .setBody("video"));

            String page = server.url("/watch").toString();
            WebMediaResolver.Result result = WebMediaResolver.resolve(
                    new OkHttpClient(), page, "TestCast");

            assertEquals(server.url("/embed").toString(), result.url);
            assertEquals(page, result.referer);
            RecordedRequest first = server.takeRequest();
            RecordedRequest second = server.takeRequest();
            assertEquals("bytes=0-131071", first.getHeader("Range"));
            assertEquals(page, second.getHeader("Referer"));
        } finally {
            server.shutdown();
        }
    }

    @Test
    public void resolveSendsInitialSenderRefererAndUserAgent() throws Exception {
        MockWebServer server = new MockWebServer();
        try {
            server.start();
            server.enqueue(new MockResponse()
                    .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .setBody("#EXTM3U\\n"));
            String page = server.url("/watch?session=secret").toString();
            String stream = server.url("/master.m3u8").toString();

            WebMediaResolver.resolve(new OkHttpClient(), stream, "Sender-UA", page);

            RecordedRequest request = server.takeRequest();
            assertEquals("Sender-UA", request.getHeader("User-Agent"));
            assertEquals(page, request.getHeader("Referer"));
        } finally {
            server.shutdown();
        }
    }

    @Test
    public void resolveReducesCrossOriginRefererToOriginOnly() throws Exception {
        MockWebServer pageServer = new MockWebServer();
        MockWebServer mediaServer = new MockWebServer();
        try {
            pageServer.start();
            mediaServer.start();
            pageServer.enqueue(new MockResponse()
                    .addHeader("Content-Type", "text/html")
                    .setBody("<iframe src='" + mediaServer.url("/embed") + "'></iframe>"));
            mediaServer.enqueue(new MockResponse()
                    .addHeader("Content-Type", "video/mp4")
                    .setBody("video"));

            String page = pageServer.url("/private/watch?token=secret").toString();
            WebMediaResolver.Result result = WebMediaResolver.resolve(
                    new OkHttpClient(), page, "TestCast");

            assertEquals(mediaServer.url("/embed").toString(), result.url);
            assertEquals(pageServer.url("/").toString(), result.referer);
            RecordedRequest mediaRequest = mediaServer.takeRequest();
            assertEquals(pageServer.url("/").toString(), mediaRequest.getHeader("Referer"));
        } finally {
            pageServer.shutdown();
            mediaServer.shutdown();
        }
    }

    @Test
    public void resolveRecognizesManifestMimeTypeWithoutFileExtension() throws Exception {
        MockWebServer server = new MockWebServer();
        try {
            server.start();
            server.enqueue(new MockResponse()
                    .addHeader("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                    .setBody("#EXTM3U\\n#EXT-X-VERSION:3\\n"));
            String url = server.url("/live?id=1").toString();

            WebMediaResolver.Result result = WebMediaResolver.resolve(
                    new OkHttpClient(), url, "TestCast");

            assertEquals(url, result.url);
            assertEquals("application/x-mpegURL", result.mimeType);
        } finally {
            server.shutdown();
        }
    }

    @Test
    public void resolveStopsAnIframeLoop() throws Exception {
        MockWebServer server = new MockWebServer();
        try {
            server.start();
            String page = server.url("/watch").toString();
            server.enqueue(new MockResponse()
                    .addHeader("Content-Type", "text/html")
                    .setBody("<iframe src='/watch'></iframe>"));
            try {
                WebMediaResolver.resolve(new OkHttpClient(), page, "TestCast");
                fail("Expected an iframe-loop error");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("Iframe loop detected"));
            }
            assertNotNull(server.takeRequest());
            assertEquals(1, server.getRequestCount());
        } finally {
            server.shutdown();
        }
    }

    @Test
    public void resolvesStaticVideoSourceAgainstPageUrl() {
        String html = "<html><body><video controls><source src='../media/movie.mp4?x=1&amp;y=2'></video></body></html>";
        assertEquals("https://media.example/media/movie.mp4?x=1&y=2",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://media.example/watch/index.html")));
    }

    @Test
    public void resolvesStaticIframeAgainstPageUrl() {
        String html = "<html><body><iframe src='/embed/player'></iframe></body></html>";
        assertEquals("https://media.example/embed/player",
                WebMediaResolver.findIframeUrl(html,
                        URI.create("https://media.example/watch/")));
    }

    @Test
    public void stripsPathAndQueryWhenRefererCrossesOrigin() {
        assertEquals("https://site.example/",
                WebMediaResolver.safeReferer(
                        "https://site.example/watch?token=secret",
                        "https://cdn.example/video.mp4"));
    }

    @Test
    public void preservesFullRefererOnSameOrigin() {
        assertEquals("https://site.example/watch?token=secret",
                WebMediaResolver.safeReferer(
                        "https://site.example/watch?token=secret",
                        "https://site.example/video.mp4"));
    }

    @Test
    public void prefersDirectStreamOverIframe() {
        String html = "<html><iframe src='/embed'></iframe>"
                + "<video src='https://cdn.example/live.m3u8'></video></html>";
        assertEquals("https://cdn.example/live.m3u8",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://site.example/watch")));
    }
    @Test
    public void resolvesOpenGraphVideoMetaTag() {
        String html = "<html><head>"
                + "<meta property='og:video' content='https://cdn.example/movie.mp4'>"
                + "</head></html>";
        assertEquals("https://cdn.example/movie.mp4",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://site.example/watch")));
    }

    @Test
    public void resolvesTwitterPlayerStreamUsingItsDeclaredMimeType() {
        String html = "<html><head>"
                + "<meta name='twitter:player:stream' content='https://cdn.example/v?id=5'>"
                + "<meta name='twitter:player:stream:content_type' content='video/mp4'>"
                + "</head></html>";
        WebMediaResolver.Result result = WebMediaResolver.findStaticMedia(html,
                URI.create("https://site.example/watch"));
        assertEquals("https://cdn.example/v?id=5", result.url);
        assertEquals("video/mp4", result.mimeType);
    }

    @Test
    public void extensionlessOpenGraphVideoUsesTypeDeclaredLater() {
        String html = "<meta property='og:video' content='/watch?id=8'>"
                + "<meta property='og:video:type' content='video/mp4'>";
        WebMediaResolver.Result result = WebMediaResolver.findStaticMedia(html,
                URI.create("https://site.example/page"));
        assertEquals("https://site.example/watch?id=8", result.url);
        assertEquals("video/mp4", result.mimeType);
    }

    @Test
    public void resolvesOpenGraphAudioAndAudioElements() {
        String meta = "<meta property='og:audio' content='https://cdn.example/podcast.mp3'>";
        assertEquals("https://cdn.example/podcast.mp3",
                WebMediaResolver.findStaticMediaUrl(meta,
                        URI.create("https://site.example/episode")));
        String element = "<audio><source src='/episode.mp3' type='audio/mpeg'></audio>";
        assertEquals("https://site.example/episode.mp3",
                WebMediaResolver.findStaticMediaUrl(element,
                        URI.create("https://site.example/episode")));
    }

    @Test
    public void recognizedOpenGraphStreamBeatsAnEarlierUnknownVideoSource() {
        String html = "<video><source src='/stream?id=1'></video>"
                + "<meta property='og:video' content='https://cdn.example/live.m3u8'>";
        assertEquals("https://cdn.example/live.m3u8",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://site.example/watch")));
    }

    @Test
    public void resolvesUnquotedAndDataFileVideoAttributes() {
        String html = "<video data-file=https://cdn.example/live.m3u8 controls></video>";
        assertEquals("https://cdn.example/live.m3u8",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://site.example/watch")));
    }

    @Test
    public void resolvesSrcsetWhenVideoSourceHasNoSrc() {
        String html = "<video><source srcset='https://cdn.example/low.mp4 480w, "
                + "https://cdn.example/high.mp4 1080w'></video>";
        assertEquals("https://cdn.example/low.mp4",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://site.example/watch")));
    }

    @Test
    public void resolvesExtensionlessSourceUsingDeclaredMimeType() {
        String html = "<video><source src='/stream?id=7' type='video/mp4'></video>";
        assertEquals("https://site.example/stream?id=7",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://site.example/watch")));
    }

    @Test
    public void resolvesEmbedElementWithDeclaredMimeType() {
        String html = "<embed src='/asset?id=9' type='video/webm'>";
        WebMediaResolver.Result result = WebMediaResolver.findStaticMedia(html,
                URI.create("https://site.example/watch"));
        assertEquals("https://site.example/asset?id=9", result.url);
        assertEquals("video/webm", result.mimeType);
    }

    @Test
    public void resolvesObjectDataAttributeAsTypedMedia() {
        String html = "<object data='/media?id=4' type='video/mp4'></object>";
        WebMediaResolver.Result result = WebMediaResolver.findStaticMedia(html,
                URI.create("https://site.example/watch"));
        assertEquals("https://site.example/media?id=4", result.url);
        assertEquals("video/mp4", result.mimeType);
    }

    @Test
    public void resolvesGenericPlayerContainerOnlyWhenItLooksLikeMedia() {
        String html = "<div data-url='/ordinary/watch'></div>"
                + "<div data-video-url='https://cdn.example/stream.mp4'></div>";
        assertEquals("https://cdn.example/stream.mp4",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://site.example/page")));
    }

    @Test
    public void doesNotTreatUnknownGenericDataUrlAsMedia() {
        String html = "<div data-url='/watch?id=2'></div>"
                + "<section data-src='/image?id=3'></section>";
        assertEquals("", WebMediaResolver.findStaticMediaUrl(html,
                URI.create("https://site.example/page")));
    }

    @Test
    public void iframePointingDirectlyToMediaIsNotFetchedAsHtml() {
        String html = "<iframe src='https://cdn.example/video.mp4'></iframe>";
        assertEquals("https://cdn.example/video.mp4",
                WebMediaResolver.findStaticMediaUrl(html,
                        URI.create("https://site.example/watch")));
    }
    @Test
    public void scriptDrivenHtmlRequiresBrowserPlayback() throws Exception {
        MockWebServer server = new MockWebServer();
        try {
            server.start();
            server.enqueue(new MockResponse()
                    .addHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody("<!doctype html><html><body><script>"
                            + "new MediaSource();document.body.dataset.ready='1';"
                            + "</script></body></html>"));
            try {
                WebMediaResolver.resolve(new OkHttpClient(),
                        server.url("/watch").toString(), "TestCast");
                fail("Expected browser playback to be required");
            } catch (WebMediaResolver.BrowserPlaybackRequiredException expected) {
                assertTrue(expected.getMessage().contains("browser playback is required"));
            }
            assertNotNull(server.takeRequest());
        } finally {
            server.shutdown();
        }
    }
}
