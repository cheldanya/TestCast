package io.github.cheldanya.testcast.playback;

import org.junit.Test;

import java.net.URI;

import static org.junit.Assert.assertEquals;

public final class WebMediaResolverTest {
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
}
