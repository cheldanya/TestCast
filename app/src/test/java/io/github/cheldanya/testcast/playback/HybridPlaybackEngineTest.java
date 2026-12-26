package io.github.cheldanya.testcast.playback;

import org.junit.Test;

import static org.junit.Assert.*;

public final class HybridPlaybackEngineTest {
    @Test
    public void routesHtmlPagesToBrowserAndKeepsDirectMediaOnMedia3() {
        FakeBackend media3 = new FakeBackend();
        FakeBrowser browser = new FakeBrowser();
        HybridPlaybackEngine hybrid = new HybridPlaybackEngine(media3, browser);

        hybrid.load("https://site.example/watch.html", "text/html", 5000L, true);
        assertEquals(1, browser.loads);
        assertEquals(0, media3.loads);
        assertEquals("https://site.example/watch.html", browser.url);

        hybrid.load("https://cdn.example/live.m3u8", "application/x-mpegURL", 0L, true);
        assertEquals(1, media3.loads);
        assertEquals(1, browser.loads);
        assertEquals("https://cdn.example/live.m3u8", media3.url);
    }

    @Test
    public void fallsBackToBrowserWhenDirectMediaPlaybackFails() {
        FakeBackend media3 = new FakeBackend();
        FakeBrowser browser = new FakeBrowser();
        HybridPlaybackEngine hybrid = new HybridPlaybackEngine(media3, browser);

        hybrid.load("https://cdn.example/master.m3u8", "application/x-mpegURL", 2500L, true);
        media3.emit(PlaybackEngine.State.ERROR);

        assertEquals(1, browser.loads);
        assertEquals("https://cdn.example/master.m3u8", browser.url);
        assertEquals(2500L, browser.startPositionMs);
        assertTrue(browser.autoplay);
        assertEquals(1, media3.loads);
    }

    @Test
    public void forwardsSenderHeadersPageAndCookieContextToBothBackends() {
        FakeBackend media3 = new FakeBackend();
        FakeBrowser browser = new FakeBrowser();
        HybridPlaybackEngine hybrid = new HybridPlaybackEngine(media3, browser);
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        headers.put("User-Agent", "Sender-UA");
        headers.put("Cookie", "session=abc");
        String page = "https://site.example/watch";

        hybrid.load("https://cdn.example/stream.m3u8", "application/x-mpegURL",
                0L, true, headers, page, page);
        assertEquals(headers, media3.headers);
        assertEquals(page, media3.pageUrl);
        assertEquals(page, media3.cookieUrl);

        hybrid.load("https://site.example/watch.html", "text/html",
                0L, true, headers, page, page);
        assertEquals(headers, browser.headers);
        assertEquals(page, browser.pageUrl);
        assertEquals(page, browser.cookieUrl);
    }

    @Test
    public void forwardsStateOnlyFromTheActiveBackend() {
        FakeBackend media3 = new FakeBackend();
        FakeBrowser browser = new FakeBrowser();
        HybridPlaybackEngine hybrid = new HybridPlaybackEngine(media3, browser);
        final int[] readyEvents = {0};
        hybrid.setListener((state, error) -> {
            if (state == PlaybackEngine.State.READY) readyEvents[0]++;
        });

        media3.emit(PlaybackEngine.State.READY);
        hybrid.load("https://site.example/watch", "text/html", 0L, true);
        media3.emit(PlaybackEngine.State.READY);
        browser.emit(PlaybackEngine.State.READY);

        assertEquals(2, readyEvents[0]);
    }

    @Test
    public void carriesVolumeMuteAndRateAcrossBackendSwitches() {
        FakeBackend media3 = new FakeBackend();
        FakeBrowser browser = new FakeBrowser();
        HybridPlaybackEngine hybrid = new HybridPlaybackEngine(media3, browser);
        hybrid.setVolume(0.35f);
        hybrid.setMuted(true);
        hybrid.setPlaybackRate(1.5f);

        hybrid.load("https://site.example/watch.html", "text/html", 0L, true);

        assertEquals(0.35f, browser.volume, 0.001f);
        assertTrue(browser.muted);
        assertEquals(1.5f, browser.rate, 0.001f);
    }

    private static class FakeBackend implements PlaybackEngine {
        Listener listener;
        String url = "";
        int loads;
        long startPositionMs;
        boolean autoplay;
        java.util.Map<String, String> headers = java.util.Collections.emptyMap();
        String pageUrl = "";
        String cookieUrl = "";
        float volume = 1.0f;
        boolean muted;
        float rate = 1.0f;
        @Override public void setListener(Listener listener) { this.listener = listener; }
        @Override public void load(String url, String mimeType, long start, boolean autoplay) {
            this.url = url; this.startPositionMs = start; this.autoplay = autoplay; loads++;
        }
        @Override public void load(String url, String mimeType, long start, boolean autoplay,
                                   java.util.Map<String, String> headers, String pageUrl,
                                   String cookieUrl) {
            this.headers = new java.util.LinkedHashMap<>(headers);
            this.pageUrl = pageUrl == null ? "" : pageUrl;
            this.cookieUrl = cookieUrl == null ? "" : cookieUrl;
            load(url, mimeType, start, autoplay);
        }
        @Override public void play() { }
        @Override public void pause() { }
        @Override public void stop() { }
        @Override public void seekTo(long position) { }
        @Override public void setVolume(float value) { volume = value; }
        @Override public void setMuted(boolean value) { muted = value; }
        @Override public void setPlaybackRate(float value) { rate = value; }
        @Override public long getPositionMs() { return 0L; }
        @Override public long getDurationMs() { return -1L; }
        @Override public boolean isPlaying() { return false; }
        @Override public State getState() { return State.IDLE; }
        @Override public int getSupportedCommands() { return COMMAND_PLAY_PAUSE | COMMAND_SEEK; }
        @Override public void release() { }
        void emit(State state) { if (listener != null) listener.onStateChanged(state, null); }
    }

    private static final class FakeBrowser extends FakeBackend { }
}
