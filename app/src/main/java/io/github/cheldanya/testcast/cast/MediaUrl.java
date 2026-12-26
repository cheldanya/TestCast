package io.github.cheldanya.testcast.cast;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Normalizes Cast content IDs and derives a safe MIME hint for playback. */
public final class MediaUrl {
    public enum Handler {
        HLS, DASH, SMOOTH_STREAMING, VIDEO, AUDIO, WEB_PAGE, UNKNOWN
    }

    /** Classifies Cast media before selecting a playback handler. */
    public static Handler handler(String url, String declaredMimeType) {
        String inferred = inferFromUrl(url);
        String mime = inferred.isEmpty() ? normalizeMime(declaredMimeType) : inferred;
        String lowerUrl = url == null ? "" : url.trim().toLowerCase(Locale.US);
        if (mime.equals("text/html") || mime.equals("application/xhtml+xml")
                || lowerUrl.matches("(?s)^https?://.*/[^?#]*\\.(html?|xhtml)(?:[?#].*)?$")) {
            return Handler.WEB_PAGE;
        }
        if (isHlsMime(mime)) return Handler.HLS;
        if (mime.equals("application/dash+xml")) return Handler.DASH;
        if (mime.equals("application/vnd.ms-sstr+xml")) return Handler.SMOOTH_STREAMING;
        if (mime.startsWith("video/")) return Handler.VIDEO;
        if (mime.startsWith("audio/")) return Handler.AUDIO;
        return Handler.UNKNOWN;
    }

    /** YouTube pages are launched by the DIAL application, never by Cast media LOAD. */
    public static boolean isYouTubePage(String value) {
        if (value == null || value.trim().isEmpty()) return false;
        try {
            URI uri = URI.create(first(value.trim()));
            String host = uri.getHost();
            if (host == null) return false;
            String normalized = host.toLowerCase(Locale.US);
            while (normalized.endsWith(".")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            return normalized.equals("youtu.be")
                    || normalized.equals("youtube.com") || normalized.endsWith(".youtube.com")
                    || normalized.equals("youtube-nocookie.com")
                    || normalized.endsWith(".youtube-nocookie.com");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    public static boolean isHlsMime(String value) {
        String mime = normalizeMime(value);
        return mime.equals("application/vnd.apple.mpegurl")
                || mime.equals("application/x-mpegurl")
                || mime.equals("application/mpegurl")
                || mime.equals("audio/mpegurl")
                || mime.equals("audio/x-mpegurl")
                || mime.equals("application/x-mpegURL".toLowerCase(Locale.US))
                || mime.equals("application/m3u8")
                || mime.equals("audio/m3u8");
    }

    public static String normalizeMime(String value) {
        if (value == null) return "";
        String normalized = value.trim().toLowerCase(Locale.US);
        int parameters = normalized.indexOf(';');
        if (parameters >= 0) normalized = normalized.substring(0, parameters).trim();
        return normalized;
    }

    private MediaUrl() { }
    private static final Pattern ALTERNATIVE_SEPARATOR = Pattern.compile(
            "(?i)(?:\\s+or\\s+(?=https?://)|%20or%20(?=https?://)"
                    + "|\\s*\\|\\s*(?=https?://)|%7C(?=https?://)"
                    + "|,\\s*(?=https?://)|\\s+(?=https?://)|%20(?=https?://))");

    public static String first(String value) {
        if (value == null || value.isEmpty()) return value == null ? "" : value;
        List<String> candidates = all(value);
        return candidates.isEmpty() ? value : candidates.get(0);
    }

    public static List<String> all(String value) {
        List<String> candidates = new ArrayList<>();
        if (value == null) return candidates;
        for (String part : ALTERNATIVE_SEPARATOR.split(value.trim())) {
            String candidate = part.trim();
            if (!candidate.isEmpty()) candidates.add(candidate);
        }
        if (candidates.isEmpty() && !value.isEmpty()) candidates.add(value);
        return candidates;
    }

    /**
     * Returns only a reliable MIME hint. A misleading sender declaration must
     * not override the actual container sniffed by Media3. VLC has been observed
     * labelling an MP4 served from an extensionless HTTP URL as audio/x-matroska.
     */
    public static String playbackMimeType(String contentId, String declaredMimeType) {
        String inferred = inferFromUrl(contentId);
        if (!inferred.isEmpty()) return inferred;

        if (declaredMimeType == null) return "";
        String normalized = declaredMimeType.trim().toLowerCase(Locale.US);
        int parameters = normalized.indexOf(';');
        if (parameters >= 0) normalized = normalized.substring(0, parameters).trim();

        if (isHlsMime(normalized)) return "application/vnd.apple.mpegurl";
        if (normalized.isEmpty()
                || "audio/x-matroska".equals(normalized)
                || "application/octet-stream".equals(normalized)
                || "binary/octet-stream".equals(normalized)
                || "*/*".equals(normalized)
                || !normalized.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")) {
            return "";
        }
        return normalized;
    }

    private static String inferFromUrl(String contentId) {
        if (contentId == null || contentId.trim().isEmpty()) return "";
        try {
            URI uri = URI.create(first(contentId.trim()));
            String path = uri.getPath();
            if (path == null) return "";
            String lower = path.toLowerCase(Locale.US);
            if (lower.endsWith(".m3u8")) return "application/vnd.apple.mpegurl";
            if (lower.endsWith(".mpd")) return "application/dash+xml";
            if (lower.endsWith(".ism") || lower.endsWith(".ism/manifest")
                    || lower.contains(".ism/manifest(")) return "application/vnd.ms-sstr+xml";
            if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4";
            if (lower.endsWith(".m4a")) return "audio/mp4";
            if (lower.endsWith(".mkv")) return "video/x-matroska";
            if (lower.endsWith(".webm")) return "video/webm";
            if (lower.endsWith(".mp3")) return "audio/mpeg";
            if (lower.endsWith(".ts")) return "video/mp2t";
            if (lower.endsWith(".ogv")) return "video/ogg";
            if (lower.endsWith(".oga")) return "audio/ogg";
        } catch (IllegalArgumentException ignored) {
            // Invalid or extensionless URLs are left to Media3's extractor sniffing.
        }
        return "";
    }

}
