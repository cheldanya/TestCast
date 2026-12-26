package io.github.cheldanya.testcast.playback;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class CookieHeaderParserTest {
    @Test
    public void convertsSafeCookiePairsToSecureCrossSiteCookies() {
        List<String> cookies = CookieHeaderParser.toSetCookieHeaders("session=abc; token=xyz", true);
        assertEquals(2, cookies.size());
        assertEquals("session=abc; Path=/; Secure; SameSite=None", cookies.get(0));
        assertEquals("token=xyz; Path=/; Secure; SameSite=None", cookies.get(1));
    }

    @Test
    public void rejectsControlCharacters() {
        List<String> cookies = CookieHeaderParser.toSetCookieHeaders(
                "session=abc; Path=/; token=xyz\r\nInjected: yes", true);
        assertTrue(cookies.isEmpty());
    }

    @Test
    public void doesNotAddSecureAttributeToHttpCookies() {
        List<String> cookies = CookieHeaderParser.toSetCookieHeaders("session=abc", false);
        assertEquals(1, cookies.size());
        assertEquals("session=abc; Path=/", cookies.get(0));
    }
}
