package io.github.cheldanya.testcast.playback;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    static final class BrowserPlaybackRequiredException extends IOException {
        BrowserPlaybackRequiredException(String message) { super(message); }
    }

    private static final int MAX_HTML_BYTES = 128 * 1024;
    private static final int MAX_IFRAME_DEPTH = 2;
    private static final Pattern TAG_PATTERN = Pattern.compile(
            "(?is)<([a-z][a-z0-9:-]*)\\b([^>]*)>");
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
        return resolve(client, startUrl, userAgent, "");
    }

    static Result resolve(OkHttpClient client, String startUrl, String userAgent,
                          String initialReferer) throws IOException {
        URI current = httpUri(startUrl);
        String referer = safeReferer(initialReferer, current.toString());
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
                    throw new BrowserPlaybackRequiredException(
                            "HTML page has no static media source; browser playback is required");
                }

                referer = safeReferer(finalUrl, candidates.iframeUrl);
                current = httpUri(candidates.iframeUrl);
            }
        }

        throw new IOException("Iframe nesting exceeds " + MAX_IFRAME_DEPTH + " levels");
    }

    static String findStaticMediaUrl(String html, URI baseUri) {
        return findStaticMedia(html, baseUri).url;
    }

    static Result findStaticMedia(String html, URI baseUri) {
        Candidates candidates = extractCandidates(html, baseUri);
        return new Result(candidates.mediaUrl, candidates.mediaMimeType, "");
    }

    static String findIframeUrl(String html, URI baseUri) {
        return extractCandidates(html, baseUri).iframeUrl;
    }

    private static final class HtmlTag {
        final String name;
        final Map<String, String> attributes;

        HtmlTag(String name, Map<String, String> attributes) {
            this.name = name;
            this.attributes = attributes;
        }
    }

    private static Map<String, String> parseAttributes(String source) {
        Map<String, String> attributes = new LinkedHashMap<>();
        Matcher matcher = ATTRIBUTE_PATTERN.matcher(source == null ? "" : source);
        while (matcher.find()) {
            String name = matcher.group(1).toLowerCase(Locale.US);
            String value = matcher.group(2) != null ? matcher.group(2)
                    : matcher.group(3) != null ? matcher.group(3) : matcher.group(4);
            if (value != null && !value.trim().isEmpty() && !attributes.containsKey(name)) {
                attributes.put(name, value.trim());
            }
        }
        return attributes;
    }

    private static String metaKey(Map<String, String> attributes) {
        String key = attributes.get("property");
        if (key == null || key.isEmpty()) key = attributes.get("name");
        if (key == null || key.isEmpty()) key = attributes.get("itemprop");
        return key == null ? "" : key.trim().toLowerCase(Locale.US);
    }

    private static boolean isVideoMetaKey(String key) {
        return "og:video".equals(key) || "og:video:url".equals(key)
                || "og:video:secure_url".equals(key)
                || "twitter:player:stream".equals(key);
    }

    private static boolean isAudioMetaKey(String key) {
        return "og:audio".equals(key) || "og:audio:url".equals(key)
                || "og:audio:secure_url".equals(key);
    }

    private static Candidates extractCandidates(String html, URI baseUri) {
        Candidates result = new Candidates();
        if (html == null || baseUri == null) return result;

        List<HtmlTag> parsedTags = new ArrayList<>();
        Matcher tags = TAG_PATTERN.matcher(html);
        String videoMetaMimeType = "";
        String audioMetaMimeType = "";

        // Read metadata types first because Open Graph commonly places the
        // stream URL and its MIME declaration in separate, unordered meta tags.
        while (tags.find()) {
            String tagName = tags.group(1).toLowerCase(Locale.US);
            Map<String, String> attributes = parseAttributes(tags.group(2));
            parsedTags.add(new HtmlTag(tagName, attributes));
            if (!"meta".equals(tagName)) continue;

            String key = metaKey(attributes);
            String content = attributes.get("content");
            if (content == null) continue;
            if ("og:video:type".equals(key)
                    || "twitter:player:stream:content_type".equals(key)) {
                videoMetaMimeType = content;
            } else if ("og:audio:type".equals(key)) {
                audioMetaMimeType = content;
            }
        }

        String unknownMediaCandidate = "";
        String unknownMediaMimeType = "";
        for (HtmlTag parsed : parsedTags) {
            String tag = parsed.name;
            Map<String, String> attributes = parsed.attributes;
            String raw = "";
            String declaredType = attributes.containsKey("type") ? attributes.get("type") : "";

            if ("meta".equals(tag)) {
                String key = metaKey(attributes);
                if (isVideoMetaKey(key)) {
                    raw = attributes.containsKey("content") ? attributes.get("content") : "";
                    declaredType = videoMetaMimeType;
                } else if (isAudioMetaKey(key)) {
                    raw = attributes.containsKey("content") ? attributes.get("content") : "";
                    declaredType = audioMetaMimeType;
                } else {
                    continue;
                }
            } else {
                boolean iframeElement = "iframe".equals(tag);
                boolean objectElement = "object".equals(tag);
                boolean explicitMediaElement = "video".equals(tag) || "audio".equals(tag)
                        || "source".equals(tag) || "embed".equals(tag)
                        || objectElement || iframeElement;

                // <object> uses data= rather than src=. Embedded media players
                // often expose their actual stream through these data-* fields.
                if (objectElement) {
                    String candidate = attributes.get("data");
                    if (candidate != null) raw = candidate;
                }

                String[] sourceAttributes = explicitMediaElement
                        ? new String[]{"src", "data-src", "data-file", "data-hls",
                                "data-video", "data-video-url", "data-stream", "data-url"}
                        : new String[]{"data-hls", "data-video", "data-video-url",
                                "data-stream", "data-file", "data-src", "data-url"};
                if (raw.isEmpty()) {
                    for (String name : sourceAttributes) {
                        String candidate = attributes.get(name);
                        if (candidate != null && !candidate.trim().isEmpty()) {
                            raw = candidate.trim();
                            break;
                        }
                    }
                }

                // Generic containers are accepted only when their URL or MIME
                // identifies media. This avoids treating arbitrary page links,
                // image lazy-load URLs or analytics endpoints as video sources.
                if (raw.isEmpty() && ("video".equals(tag) || "audio".equals(tag)
                        || "source".equals(tag) || "embed".equals(tag))) {
                    String srcset = attributes.get("srcset");
                    if (srcset != null && !srcset.trim().isEmpty()) {
                        String firstCandidate = srcset.trim().split("\\s*,\\s*", 2)[0];
                        raw = firstCandidate.split("\\s+", 2)[0];
                    }
                }
            }

            if (raw.isEmpty()) continue;
            String resolved = resolveUrl(baseUri, decodeHtml(raw.trim()));
            if (resolved.isEmpty()) continue;

            MediaUrl.Handler kind = MediaUrl.handler(resolved, declaredType);
            boolean recognizedMedia = kind == MediaUrl.Handler.HLS
                    || kind == MediaUrl.Handler.DASH
                    || kind == MediaUrl.Handler.SMOOTH_STREAMING
                    || kind == MediaUrl.Handler.VIDEO
                    || kind == MediaUrl.Handler.AUDIO;

            if (("iframe".equals(tag) && !recognizedMedia)
                    || ("object".equals(tag) && kind == MediaUrl.Handler.WEB_PAGE)) {
                if (result.iframeUrl.isEmpty()) result.iframeUrl = resolved;
            } else if (recognizedMedia && result.mediaUrl.isEmpty()) {
                result.mediaUrl = resolved;
                result.mediaMimeType = MediaUrl.playbackMimeType(resolved, declaredType);
            } else if (unknownMediaCandidate.isEmpty()
                    && ("video".equals(tag) || "audio".equals(tag)
                    || "source".equals(tag) || "embed".equals(tag)
                    || "object".equals(tag))) {
                // Keep extensionless candidates only from actual media elements.
                // Generic data-* attributes must identify media by extension or MIME.
                unknownMediaCandidate = resolved;
                unknownMediaMimeType = MediaUrl.playbackMimeType(resolved, declaredType);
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
