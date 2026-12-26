package io.github.cheldanya.testcast.playback;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import io.github.cheldanya.testcast.cast.MediaUrl;

/**
 * Resolves simple HTML video pages and iframe wrappers to a direct stream URL.
 *
 * This deliberately handles static video/source/iframe markup only. It does not
 * execute JavaScript, bypass DRM, or emulate a full browser receiver.
 */
final class WebMediaResolver {
    private static final int MAX_HTML_BYTES = 128 * 1024;
    private static final int MAX_IFRAME_DEPTH = 2;
    private static final Pattern TAG_PATTERN = Pattern.compile(
            "(?is)<(video|source|iframe)\\b([^>]*)>");
    private static final Pattern ATTRIBUTE_PATTERN = Pattern.compile(
            "(?is)\\b([a-z_:][-a-z0-9_:.]*)\\s*=\\s*(?:\\\"([^\\\"]*)\\\"|'([^']*)'|([^\\s>]+))");

    static final class Result {
        final String url;
        final String mimeType;
        final String referer;

        Result(String url, String mimeType, String referer) {
            this.url = url;
            this.mimeType = mimeType == null ? "" : mimeType;
            this.referer = referer == null ? "" : referer;
        }
    }

    private static final class Candidates {
        String mediaUrl = "";
        String mediaMimeType = "";
        String iframeUrl = "";
    }

    static Result resolve(OkHttpClient client, String startUrl, String userAgent)
            throws IOException {
        URI current = httpUri(startUrl);
        String referer = "";
        Set<String> visited = new LinkedHashSet<>();

        for (int depth = 0; depth <= MAX_IFRAME_DEPTH; depth++) {
            String requestUrl = current.toString();
            if (!visited.add(requestUrl)) {
                throw new IOException("Iframe loop detected at " + safeHost(requestUrl));
            }

            Request.Builder request = new Request.Builder()
                    .url(requestUrl)
                    .get()
                    .header("User-Agent", userAgent == null ? "TestCast" : userAgent)
                    .header("Accept", "text/html,video/*,audio/*,application/x-mpegURL,"
                            + "application/dash+xml,*/*;q=0.8")
                    .header("Range", "bytes=0-" + (MAX_HTML_BYTES - 1));
            if (!referer.isEmpty()) request.header("Referer", referer);

            try (Response response = client.newCall(request.build()).execute()) {
                if (!response.isSuccessful()) {
                    throw new IOException("HTTP " + response.code()
                            + " while resolving " + safeHost(requestUrl));
                }

                String finalUrl = response.request().url().toString();
                String contentType = response.header("Content-Type", "");
                String normalizedType = MediaUrl.normalizeMime(contentType);

                if (MediaUrl.isHlsMime(normalizedType)
                        || MediaUrl.handler(finalUrl, contentType) == MediaUrl.Handler.HLS) {
                    return new Result(finalUrl, "application/x-mpegURL",
                            safeReferer(referer, finalUrl));
                }
                if (normalizedType.equals("application/dash+xml")) {
                    return new Result(finalUrl, "application/dash+xml",
                            safeReferer(referer, finalUrl));
                }
                if (normalizedType.equals("application/vnd.ms-sstr+xml")) {
                    return new Result(finalUrl, "application/vnd.ms-sstr+xml",
                            safeReferer(referer, finalUrl));
                }
                if (normalizedType.startsWith("video/")
                        || normalizedType.startsWith("audio/")) {
                    return new Result(finalUrl, contentType,
                            safeReferer(referer, finalUrl));
                }

                String body = response.body() == null ? ""
                        : response.peekBody(MAX_HTML_BYTES).string();
                if (body.trim().startsWith("#EXTM3U")) {
                    return new Result(finalUrl, "application/x-mpegURL",
                            safeReferer(referer, finalUrl));
                }
                if (looksLikeDash(body)) {
                    return new Result(finalUrl, "application/dash+xml",
                            safeReferer(referer, finalUrl));
                }

                boolean html = normalizedType.equals("text/html")
                        || normalizedType.equals("application/xhtml+xml")
                        || looksLikeHtml(body)
                        || MediaUrl.handler(finalUrl, "") == MediaUrl.Handler.WEB_PAGE;
                if (!html) {
                    // Unknown extensionless URLs and octet-stream endpoints are left
                    // for Media3's extractor sniffing rather than guessed as HTML.
                    return new Result(finalUrl, contentType,
                            safeReferer(referer, finalUrl));
                }

                Candidates candidates = extractCandidates(body, URI.create(finalUrl));
                if (!candidates.mediaUrl.isEmpty()) {
                    String mime = candidates.mediaMimeType;
                    return new Result(candidates.mediaUrl, mime,
                            safeReferer(finalUrl, candidates.mediaUrl));
                }
                if (candidates.iframeUrl.isEmpty()) {
                    throw new IOException("HTML page has no static video/source/iframe URL; "
                            + "JavaScript-only or DRM players need a browser receiver");
                }

                referer = safeReferer(finalUrl, candidates.iframeUrl);
                current = httpUri(candidates.iframeUrl);
            }
        }

        throw new IOException("Iframe nesting exceeds " + MAX_IFRAME_DEPTH + " levels");
    }

    static String findStaticMediaUrl(String html, URI baseUri) {
        return extractCandidates(html, baseUri).mediaUrl;
    }

    static String findIframeUrl(String html, URI baseUri) {
        return extractCandidates(html, baseUri).iframeUrl;
    }

    private static Candidates extractCandidates(String html, URI baseUri) {
        Candidates result = new Candidates();
        if (html == null || baseUri == null) return result;

        Matcher tags = TAG_PATTERN.matcher(html);
        String unknownMediaCandidate = "";
        String unknownMediaMimeType = "";
        while (tags.find()) {
            String tag = tags.group(1).toLowerCase(Locale.US);
            String attributes = tags.group(2);
            Matcher attrs = ATTRIBUTE_PATTERN.matcher(attributes);
            String raw = "";
            String declaredType = "";
            while (attrs.find()) {
                String name = attrs.group(1).toLowerCase(Locale.US);
                String value = attrs.group(2) != null ? attrs.group(2)
                        : attrs.group(3) != null ? attrs.group(3) : attrs.group(4);
                if (value == null || value.trim().isEmpty()) continue;
                if ("type".equals(name)) declaredType = value.trim();
                if (("src".equals(name) || "data-src".equals(name)
                        || "data-file".equals(name) || "data-hls".equals(name)
                        || "data-video".equals(name)) && raw.isEmpty()) {
                    raw = value.trim();
                } else if ("srcset".equals(name) && raw.isEmpty()) {
                    // For video sources, the first srcset candidate is the safest
                    // deterministic fallback when no explicit src is present.
                    String firstCandidate = value.trim().split("\\s*,\\s*", 2)[0];
                    raw = firstCandidate.split("\\s+", 2)[0];
                }
            }
            if (raw == null || raw.trim().isEmpty()) continue;

            String resolved = resolveUrl(baseUri, decodeHtml(raw.trim()));
            if (resolved.isEmpty()) continue;
            MediaUrl.Handler kind = MediaUrl.handler(resolved, declaredType);
            boolean recognizedMedia = kind == MediaUrl.Handler.HLS
                    || kind == MediaUrl.Handler.DASH
                    || kind == MediaUrl.Handler.SMOOTH_STREAMING
                    || kind == MediaUrl.Handler.VIDEO
                    || kind == MediaUrl.Handler.AUDIO;

            if ("iframe".equals(tag)) {
                if (recognizedMedia) {
                    if (result.mediaUrl.isEmpty()) {
                        result.mediaUrl = resolved;
                        result.mediaMimeType = MediaUrl.playbackMimeType(resolved, declaredType);
                    }
                } else if (result.iframeUrl.isEmpty()) {
                    result.iframeUrl = resolved;
                }
            } else {
                if (recognizedMedia && result.mediaUrl.isEmpty()) {
                    result.mediaUrl = resolved;
                    result.mediaMimeType = MediaUrl.playbackMimeType(resolved, declaredType);
                } else if (unknownMediaCandidate.isEmpty()) {
                    unknownMediaCandidate = resolved;
                    unknownMediaMimeType = MediaUrl.playbackMimeType(resolved, declaredType);
                }
            }
        }

        if (result.mediaUrl.isEmpty() && !unknownMediaCandidate.isEmpty()) {
            result.mediaUrl = unknownMediaCandidate;
            result.mediaMimeType = unknownMediaMimeType;
        }
        return result;
    }

    private static URI httpUri(String value) throws IOException {
        try {
            URI uri = URI.create(value.trim());
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http")
                    || scheme.equalsIgnoreCase("https")) || uri.getHost() == null) {
                throw new IOException("Only absolute HTTP(S) page URLs can be resolved");
            }
            return uri;
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid page URL", error);
        }
    }

    private static String resolveUrl(URI base, String value) {
        if (value == null || value.isEmpty() || value.startsWith("#")
                || value.startsWith("javascript:") || value.startsWith("data:")
                || value.startsWith("blob:")) return "";
        try {
            URI resolved = base.resolve(value);
            String scheme = resolved.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http")
                    || scheme.equalsIgnoreCase("https")) || resolved.getHost() == null) return "";
            return resolved.toString();
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static String decodeHtml(String value) {
        return value.replace("&amp;", "&")
                .replace("&#38;", "&")
                .replace("&#x26;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'");
    }

    private static boolean looksLikeHtml(String body) {
        if (body == null) return false;
        String value = body.trim().toLowerCase(Locale.US);
        return value.startsWith("<!doctype html")
                || value.startsWith("<html")
                || value.startsWith("<video")
                || value.startsWith("<iframe")
                || value.contains("<video ")
                || value.contains("<iframe ");
    }

    private static boolean looksLikeDash(String body) {
        if (body == null) return false;
        String value = body.toLowerCase(Locale.US);
        return value.contains("<mpd") && value.contains("xmlns");
    }

    /**
     * Match browser referrer policy: retain the full URL on the same origin,
     * but never forward path/query tokens to a different host.
     */
    static String safeReferer(String sourcePage, String destinationUrl) {
        if (sourcePage == null || sourcePage.isEmpty()) return "";
        try {
            URI source = URI.create(sourcePage);
            URI destination = destinationUrl == null || destinationUrl.isEmpty()
                    ? null : URI.create(destinationUrl);
            if (destination == null || source.getHost() == null) return "";
            boolean sameOrigin = source.getScheme().equalsIgnoreCase(destination.getScheme())
                    && source.getHost().equalsIgnoreCase(destination.getHost())
                    && effectivePort(source) == effectivePort(destination);
            if (sameOrigin) return sourcePage;
            return source.getScheme() + "://" + source.getRawAuthority() + "/";
        } catch (RuntimeException invalid) {
            return "";
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String safeHost(String value) {
        try {
            String host = URI.create(value).getHost();
            return host == null ? "<unknown>" : host;
        } catch (RuntimeException ignored) {
            return "<invalid-url>";
        }
    }

    private WebMediaResolver() { }
}
