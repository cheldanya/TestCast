package io.github.cheldanya.testcast.playback;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastUserAgentTest {
    @Test public void extractsChromiumVersionFromWebViewUa() {
        assertEquals("134.0.6998.39", CastUserAgent.chromiumVersion(
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                        + "(KHTML, like Gecko) Chrome/134.0.6998.39 Mobile Safari/537.36"));
    }

    @Test public void createsDesktopChromecastUaWithoutAndroidMobileTokens() {
        String ua = CastUserAgent.forChromiumVersion("134.0.6998.39");
        assertTrue(ua.contains("(X11; Linux x86_64)"));
        assertTrue(ua.contains("Chrome/134.0.6998.39"));
        assertTrue(ua.endsWith("CrKey/1.56.500000 DeviceType/Chromecast"));
        assertFalse(ua.contains("Android"));
        assertFalse(ua.contains("Mobile"));
    }

    @Test public void invalidChromiumVersionUsesSafeFallback() {
        assertTrue(CastUserAgent.forChromiumVersion("bad/version").contains("Chrome/120.0.0.0"));
    }
}
