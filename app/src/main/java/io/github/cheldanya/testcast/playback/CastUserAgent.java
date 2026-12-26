package io.github.cheldanya.testcast.playback;

import android.content.Context;
import android.webkit.WebSettings;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Builds a Cast-like UA from the Chromium version actually installed on the TV. */
public final class CastUserAgent {
    private static final String CAST_SUFFIX = "CrKey/1.56.500000 DeviceType/Chromecast";
    private static final Pattern CHROMIUM_VERSION =
            Pattern.compile("(?:Chrome|Chromium)/([0-9]+(?:\\.[0-9]+){1,3})");

    private CastUserAgent() { }

    public static String forContext(Context context) {
        String value = "";
        try {
            value = WebSettings.getDefaultUserAgent(context);
        } catch (RuntimeException ignored) { }
        if (value == null || value.trim().isEmpty()) {
            value = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
        }
        String base = value.replace("; wv)", ")")
                .replace(" Version/4.0", "")
                .replace(" Mobile Safari/", " Safari/")
                .replaceAll("(?i)\\s+CrKey/[^\\s]+", "")
                .replaceAll("(?i)\\s+DeviceType/[^\\s]+", "")
                .trim();
        return base + " " + CAST_SUFFIX;
    }

    public static String chromiumVersion(String userAgent) {
        if (userAgent == null) return "unknown";
        Matcher matcher = CHROMIUM_VERSION.matcher(userAgent);
        return matcher.find() ? matcher.group(1) : "unknown";
    }
}
