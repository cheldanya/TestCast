package io.github.cheldanya.testcast.playback;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Converts a sender Cookie header into safe host-scoped WebView cookies. */
final class CookieHeaderParser {
    private CookieHeaderParser() { }

    static List<String> toSetCookieHeaders(String header, boolean secure) {
        if (header == null || header.trim().isEmpty() || header.length() > 8192
                || header.indexOf('\r') >= 0 || header.indexOf('\n') >= 0) {
            return Collections.emptyList();
        }
        List<String> result = new ArrayList<>();
        for (String part : header.split(";")) {
            String pair = part.trim();
            int equals = pair.indexOf('=');
            if (equals <= 0) continue;
            String name = pair.substring(0, equals).trim();
            String value = pair.substring(equals + 1).trim();
            if (!isCookieToken(name) || name.startsWith("$") || value.isEmpty()
                    || containsControl(value)
                    || "path".equalsIgnoreCase(name)
                    || "domain".equalsIgnoreCase(name)
                    || "expires".equalsIgnoreCase(name)
                    || "max-age".equalsIgnoreCase(name)
                    || "secure".equalsIgnoreCase(name)
                    || "httponly".equalsIgnoreCase(name)
                    || "samesite".equalsIgnoreCase(name)) continue;
            String setCookie = name + "=" + value + "; Path=/";
            if (secure) setCookie += "; Secure; SameSite=None";
            result.add(setCookie);
        }
        return Collections.unmodifiableList(result);
    }

    private static boolean isCookieToken(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c >= 0x7f || "()<>@,;:\\\"/[]?={}".indexOf(c) >= 0) return false;
        }
        return true;
    }

    private static boolean containsControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }
}
