package io.github.cheldanya.testcast.playback;

import android.content.Context;
import android.webkit.WebSettings;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Builds a desktop-class Cast receiver UA using the Chromium engine installed on the TV. */
public final class CastUserAgent {
    private static final String CAST_SUFFIX = "CrKey/1.56.500000 DeviceType/Chromecast";
    private static final String FALLBACK_CHROMIUM = "120.0.0.0";
    private static final Pattern CHROMIUM_VERSION =
            Pattern.compile("(?:Chrome|Chromium)/([0-9]+(?:\\.[0-9]+){1,3})");

    private CastUserAgent() { }

    public static String forContext(Context context) {
        String value = "";
        try {
            value = WebSettings.getDefaultUserAgent(context);
        } catch (RuntimeException ignored) { }
        String version = chromiumVersion(value);
        if ("unknown".equals(version)) version = FALLBACK_CHROMIUM;
        return forChromiumVersion(version);
    }

    /**
     * Chromecast uses a desktop/Linux-style UA rather than Android WebView's
     * Android/mobile UA. Keep the actual local Chromium version to avoid
     * advertising a browser engine that is not installed on the receiver.
     */
    static String forChromiumVersion(String version) {
        String safeVersion = version == null || !version.matches("[0-9]+(?:\\.[0-9]+){1,3}")
                ? FALLBACK_CHROMIUM : version;
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/" + safeVersion
                + " Safari/537.36 " + CAST_SUFFIX;
    }

    public static String chromiumVersion(String userAgent) {
        if (userAgent == null) return "unknown";
        Matcher matcher = CHROMIUM_VERSION.matcher(userAgent);
        return matcher.find() ? matcher.group(1) : "unknown";
    }
}
