package io.github.cheldanya.testcast.dial;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.cheldanya.testcast.runtime.PortReclaimer;

/**
 * YouTube-only DIAL endpoint: SSDP discovery and /apps/YouTube lifecycle.
 * It deliberately does not implement a generic DIAL application launcher.
 */
public final class YouTubeDialServer {
    private static final String TAG = "TestCast/YouTubeDIAL";
    private static final int HTTP_PORT = 8008;
    private static final int SSDP_PORT = 1900;
    private static final String SSDP_ADDRESS = "239.255.255.250";
    private static final String DIAL_DEVICE_TYPE =
            "urn:dial-multiscreen-org:device:dial:1";
    private static final String DIAL_SERVICE_TYPE =
            "urn:dial-multiscreen-org:service:dial:1";

    private final Context context;
    private final String friendlyName;
    private final String udn;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService httpWorkers = Executors.newCachedThreadPool();
    private volatile ServerSocket httpServer;
    private volatile MulticastSocket ssdpSocket;
    private volatile boolean youtubeRunning;
    private volatile String runId = "1";
    private volatile Thread httpThread;
    private volatile Thread ssdpThread;

    public YouTubeDialServer(Context context, String friendlyName, String deviceId) {
        this.context = context.getApplicationContext();
        this.friendlyName = cleanXml(friendlyName == null ? "TestCast" : friendlyName);
        String id = deviceId == null ? UUID.randomUUID().toString() : deviceId;
        this.udn = id.startsWith("uuid:") ? id.substring(5) : id;
    }

    public synchronized void start() throws Exception {
        if (running.get()) return;
        ServerSocket server = createHttpServer();
        MulticastSocket multicast;
        try {
            multicast = createSsdpSocket();
        } catch (Exception error) {
            try { server.close(); } catch (Exception ignored) { }
            throw error;
        }
        httpServer = server;
        ssdpSocket = multicast;
        running.set(true);

        httpThread = new Thread(this::httpLoop, "TestCast-DIAL-HTTP");
        httpThread.setDaemon(true);
        httpThread.start();

        ssdpThread = new Thread(() -> ssdpLoop(multicast), "TestCast-DIAL-SSDP");
        ssdpThread.setDaemon(true);
        ssdpThread.start();

        Log.i(TAG, "YouTube DIAL HTTP active on TCP/" + HTTP_PORT
                + " and SSDP UDP/" + SSDP_PORT);
    }

    private ServerSocket createHttpServer() throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            try {
                server.bind(new InetSocketAddress(
                        InetAddress.getByName("0.0.0.0"), HTTP_PORT), 24);
                return server;
            } catch (BindException conflict) {
                try { server.close(); } catch (Exception ignored) { }
                if (attempt != 0 || !PortReclaimer.reclaimTcp(HTTP_PORT)) throw conflict;
                Log.w(TAG, "Reclaimed a third-party TCP/" + HTTP_PORT
                        + " owner; retrying DIAL HTTP bind");
            }
        }
        throw new BindException("TCP/" + HTTP_PORT + " remains occupied");
    }

    private MulticastSocket createSsdpSocket() throws Exception {
        InetAddress group = InetAddress.getByName(SSDP_ADDRESS);
        for (int attempt = 0; attempt < 2; attempt++) {
            MulticastSocket socket = new MulticastSocket(null);
            socket.setReuseAddress(true);
            try {
                socket.bind(new InetSocketAddress(SSDP_PORT));
                socket.setTimeToLive(2);
                socket.setSoTimeout(1500);
                socket.joinGroup(group);
                return socket;
            } catch (BindException conflict) {
                socket.close();
                if (attempt != 0 || !PortReclaimer.reclaimUdp(SSDP_PORT)) throw conflict;
                Log.w(TAG, "Reclaimed a third-party UDP/" + SSDP_PORT
                        + " owner; retrying SSDP bind");
            } catch (Exception error) {
                socket.close();
                throw error;
            }
        }
        throw new BindException("UDP/" + SSDP_PORT + " remains occupied");
    }

    public synchronized void stop() {
        running.set(false);
        ServerSocket server = httpServer;
        httpServer = null;
        if (server != null) {
            try { server.close(); } catch (Exception ignored) { }
        }
        MulticastSocket multicast = ssdpSocket;
        ssdpSocket = null;
        if (multicast != null) multicast.close();
        Thread http = httpThread;
        Thread ssdp = ssdpThread;
        httpThread = null;
        ssdpThread = null;
        if (http != null) http.interrupt();
        if (ssdp != null) ssdp.interrupt();
        httpWorkers.shutdownNow();
        youtubeRunning = false;
        YouTubeDialActivity.stopCurrent();
        Log.i(TAG, "YouTube DIAL stopped");
    }

    public boolean isRunning() {
        return running.get() && httpServer != null && !httpServer.isClosed();
    }

    private void httpLoop() {
        while (running.get()) {
            try {
                Socket socket = httpServer.accept();
                httpWorkers.execute(() -> handleHttp(socket));
            } catch (Exception error) {
                if (running.get()) Log.e(TAG, "DIAL HTTP accept failed", error);
                break;
            }
        }
    }

    private void handleHttp(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(7000);
            InputStream input = client.getInputStream();
            OutputStream output = client.getOutputStream();
            HttpRequest request = readRequest(input);
            if (request == null) return;
            String host = request.headers.get("host");
            if (host == null || host.trim().isEmpty()) host = localIp() + ":" + HTTP_PORT;
            String base = "http://" + host + "/";

            if ("OPTIONS".equals(request.method)) {
                respond(output, 200, "OK", "text/plain", new byte[0],
                        "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n"
                                + "Access-Control-Allow-Headers: Content-Type\r\n");
                return;
            }

            String path = request.path;
            if ("GET".equals(request.method) && "/ssdp/device-desc.xml".equals(path)) {
                String xml = deviceDescription(base);
                respond(output, 200, "OK", "text/xml; charset=utf-8",
                        xml.getBytes(StandardCharsets.UTF_8),
                        "Application-URL: " + base + "apps/\r\n"
                                + "Access-Control-Expose-Headers: Location, Application-URL\r\n");
                return;
            }

            if ("GET".equals(request.method) && "/ssdp/notfound".equals(path)) {
                String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                        + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
                        + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                        + "<actionList></actionList><serviceStateTable></serviceStateTable></scpd>";
                respond(output, 200, "OK", "text/xml; charset=utf-8",
                        xml.getBytes(StandardCharsets.UTF_8),
                        "Application-URL: " + base + "apps/\r\n");
                return;
            }

            if ("GET".equals(request.method) && "/apps/".equals(path)) {
                respond(output, 200, "OK", "text/plain",
                        "YouTube".getBytes(StandardCharsets.UTF_8),
                        "Application-URL: " + base + "apps/\r\n");
                return;
            }

            if (path.equals("/apps/YouTube") && "GET".equals(request.method)) {
                String xml = youtubeStatus(base);
                respond(output, 200, "OK", "text/xml; charset=utf-8",
                        xml.getBytes(StandardCharsets.UTF_8),
                        "Application-URL: " + base + "apps/\r\n");
                return;
            }

            if (path.equals("/apps/YouTube") && "POST".equals(request.method)) {
                String payload = dialPayload(request);
                String additionalDataUrl = additionalDataUrl(request, payload);
                payload = removeAdditionalDataParameter(payload);
                String newRunId = UUID.randomUUID().toString();
                if (!launchYouTube(payload, additionalDataUrl)) {
                    String error = "YouTube TV receiver could not be launched";
                    respond(output, 503, "Service Unavailable", "text/plain",
                            error.getBytes(StandardCharsets.UTF_8), "");
                    return;
                }
                youtubeRunning = true;
                runId = newRunId;
                Log.i(TAG, "DIAL launch accepted payloadBytes="
                        + payload.getBytes(StandardCharsets.UTF_8).length
                        + " additionalDataUrl=" + (!additionalDataUrl.isEmpty()));
                respond(output, 201, "Created", "text/plain", new byte[0],
                        "Location: " + base + "apps/YouTube/run/" + runId + "\r\n"
                                + "Application-URL: " + base + "apps/\r\n");
                return;
            }

            if (path.startsWith("/apps/YouTube/run/")) {
                if ("GET".equals(request.method)) {
                    String xml = youtubeStatus(base);
                    respond(output, 200, "OK", "text/xml; charset=utf-8",
                            xml.getBytes(StandardCharsets.UTF_8), "");
                    return;
                }
                if ("DELETE".equals(request.method)) {
                    youtubeRunning = false;
                    YouTubeDialActivity.stopCurrent();
                    respond(output, 200, "OK", "text/plain", new byte[0], "");
                    return;
                }
            }

            respond(output, 404, "Not Found", "text/plain",
                    "Not found".getBytes(StandardCharsets.UTF_8), "");
        } catch (Exception error) {
            Log.w(TAG, "DIAL HTTP request failed", error);
        }
    }

    private boolean launchYouTube(String payload, String additionalDataUrl) {
        try {
            YouTubeDialActivity.startOrUpdate(context, payload, additionalDataUrl);
            // Do not acknowledge DIAL POST until Android has actually created
            // the receiver surface; a background-start denial otherwise looks
            // like a successful launch to the sender.
            for (int attempt = 0; attempt < 25; attempt++) {
                if (YouTubeDialActivity.isRunning()) {
                    Log.i(TAG, "Embedded YouTube TV activity is running");
                    return true;
                }
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            Log.e(TAG, "Android did not create the embedded YouTube TV activity");
            return false;
        } catch (Exception error) {
            Log.e(TAG, "Could not launch embedded YouTube TV activity", error);
            return false;
        }
    }

    /** Keep the original DIAL request payload intact for youtube.com/tv. */
    private static String dialPayload(HttpRequest request) {
        String body = request.body == null ? ""
                : new String(request.body, StandardCharsets.UTF_8).trim();
        if (body.startsWith("{")) {
            Map<String, String> values = parseBody(request.body);
            StringBuilder encoded = new StringBuilder();
            for (Map.Entry<String, String> entry : values.entrySet()) {
                if (encoded.length() > 0) encoded.append('&');
                encoded.append(urlEncode(entry.getKey()));
                encoded.append('=');
                encoded.append(urlEncode(entry.getValue()));
            }
            body = encoded.toString();
        }
        String query = request.query == null ? "" : request.query.trim();
        if (body.isEmpty()) return stripLeadingSeparators(query);
        if (query.isEmpty()) return stripLeadingSeparators(body);
        return stripLeadingSeparators(body) + "&" + stripLeadingSeparators(query);
    }

    private static String additionalDataUrl(HttpRequest request, String payload) {
        String value = request.headers.get("additionaldataurl");
        if (value == null || value.isEmpty()) {
            value = request.headers.get("x-additional-data-url");
        }
        if (value == null || value.isEmpty()) {
            value = request.headers.get("additional-data-url");
        }
        if (value == null || value.isEmpty()) {
            Map<String, String> values = parseParameters(payload);
            value = values.get("additionalDataUrl");
            if (value == null) value = values.get("additional_data_url");
        }
        if (value == null) return "";
        String result = value.trim();
        if (result.isEmpty()) return "";
        if (result.startsWith("?") || result.startsWith("&")) {
            return stripLeadingSeparators(result);
        }
        if (result.startsWith("http://") || result.startsWith("https://")) {
            return "additionalDataUrl=" + urlEncode(result);
        }
        if (result.matches("^[A-Za-z][A-Za-z0-9_.-]*=.*")) {
            return result;
        }
        return "additionalDataUrl=" + urlEncode(result);
    }

    /** URL-encode using the API-1 overload; UTF-8 is guaranteed by Android. */
    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException("UTF-8 is not available", impossible);
        }
    }

    private static String removeAdditionalDataParameter(String payload) {
        if (payload == null || payload.isEmpty()) return "";
        StringBuilder result = new StringBuilder();
        for (String part : payload.split("&")) {
            int equals = part.indexOf('=');
            String key = equals < 0 ? part : part.substring(0, equals);
            String decodedKey = decode(key);
            if ("additionalDataUrl".equalsIgnoreCase(decodedKey)
                    || "additional_data_url".equalsIgnoreCase(decodedKey)) continue;
            if (result.length() > 0) result.append('&');
            result.append(part);
        }
        return result.toString();
    }

    private static String stripLeadingSeparators(String value) {
        if (value == null) return "";
        String result = value.trim();
        while (result.startsWith("?") || result.startsWith("&")) {
            result = result.substring(1);
        }
        return result;
    }

    private String deviceDescription(String base) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                + "<URLBase>" + base + "</URLBase><device>"
                + "<deviceType>" + DIAL_DEVICE_TYPE + "</deviceType>"
                + "<friendlyName>" + friendlyName + "</friendlyName>"
                + "<manufacturer>TestCast Project</manufacturer>"
                + "<manufacturerURL>https://github.com/cheldanya/TestCast</manufacturerURL>"
                + "<modelName>TestCast Android TV</modelName>"
                + "<modelDescription>TestCast YouTube DIAL receiver</modelDescription>"
                + "<modelURL>https://github.com/cheldanya/TestCast</modelURL>"
                + "<UDN>uuid:" + cleanXml(udn) + "</UDN>"
                + "<serviceList><service><serviceType>" + DIAL_SERVICE_TYPE + "</serviceType>"
                + "<serviceId>urn:dial-multiscreen-org:serviceId:dial</serviceId>"
                + "<controlURL>/ssdp/notfound</controlURL>"
                + "<eventSubURL>/ssdp/notfound</eventSubURL>"
                + "<SCPDURL>/ssdp/notfound</SCPDURL>"
                + "</service></serviceList></device></root>";
    }

    private String youtubeStatus(String base) {
        boolean active = youtubeRunning && YouTubeDialActivity.isRunning();
        String state = active ? "running" : "stopped";
        String link = base + "apps/YouTube/run/" + runId;
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<service xmlns=\"urn:dial-multiscreen-org:schemas:dial\">"
                + "<name>YouTube</name><options allowStop=\"true\"/>"
                + "<state>" + state + "</state>"
                + (active ? "<link rel=\"run\" href=\"" + link + "\"/>" : "")
                + "</service>";
    }

    private void ssdpLoop(MulticastSocket socket) {
        InetAddress group = null;
        try {
            group = InetAddress.getByName(SSDP_ADDRESS);
            long lastNotify = 0L;
            byte[] buffer = new byte[4096];

            while (running.get() && !socket.isClosed()) {
                long now = System.currentTimeMillis();
                if (now - lastNotify >= 60_000L) {
                    sendAlive(socket, group);
                    lastNotify = now;
                }
                try {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    socket.receive(packet);
                    String message = new String(packet.getData(), packet.getOffset(),
                            packet.getLength(), StandardCharsets.US_ASCII);
                    if (!message.toUpperCase(Locale.US).startsWith("M-SEARCH")) continue;
                    String target = headerValue(message, "ST");
                    if (target == null) target = "ssdp:all";
                    String upper = target.toUpperCase(Locale.US);
                    if ("SSDP:ALL".equals(upper)
                            || DIAL_DEVICE_TYPE.equalsIgnoreCase(target)
                            || DIAL_SERVICE_TYPE.equalsIgnoreCase(target)
                            || "UPNP:ROOTDEVICE".equals(upper)
                            || ("UUID:" + udn).equalsIgnoreCase(target)) {
                        String replyTarget = "SSDP:ALL".equals(upper)
                                ? DIAL_DEVICE_TYPE : target;
                        sendSearchResponse(socket, packet.getAddress(), packet.getPort(), replyTarget);
                    }
                } catch (SocketTimeoutException ignored) {
                    // Periodic SSDP alive announcements are sent above.
                }
            }
        } catch (Exception error) {
            if (running.get()) Log.e(TAG, "YouTube DIAL SSDP listener failed", error);
        } finally {
            if (ssdpSocket == socket) ssdpSocket = null;
            try {
                if (group != null) socket.leaveGroup(group);
            } catch (Exception ignored) { }
            socket.close();
        }
    }

    private void sendAlive(MulticastSocket socket, InetAddress group) {
        try {
            String location = "http://" + localIp() + ":" + HTTP_PORT + "/ssdp/device-desc.xml";
            String packet = "NOTIFY * HTTP/1.1\r\n"
                    + "HOST: " + SSDP_ADDRESS + ":" + SSDP_PORT + "\r\n"
                    + "CACHE-CONTROL: max-age=1800\r\n"
                    + "LOCATION: " + location + "\r\n"
                    + "NT: " + DIAL_DEVICE_TYPE + "\r\n"
                    + "NTS: ssdp:alive\r\n"
                    + "SERVER: Android/14 UPnP/1.0 TestCast/0.1\r\n"
                    + "USN: uuid:" + udn + "::" + DIAL_DEVICE_TYPE + "\r\n\r\n";
            send(socket, packet, group, SSDP_PORT);
        } catch (Exception error) {
            Log.w(TAG, "Could not announce DIAL device", error);
        }
    }

    private void sendSearchResponse(MulticastSocket socket, InetAddress address,
                                    int port, String target) throws Exception {
        String location = "http://" + localIp() + ":" + HTTP_PORT + "/ssdp/device-desc.xml";
        String usn = target.startsWith("uuid:") ? "uuid:" + udn
                : "uuid:" + udn + "::" + target;
        String packet = "HTTP/1.1 200 OK\r\n"
                + "CACHE-CONTROL: max-age=1800\r\n"
                + "DATE: " + new java.text.SimpleDateFormat(
                        "EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).format(new java.util.Date()) + "\r\n"
                + "EXT:\r\n"
                + "LOCATION: " + location + "\r\n"
                + "SERVER: Android/14 UPnP/1.0 TestCast/0.1\r\n"
                + "ST: " + target + "\r\n"
                + "USN: " + usn + "\r\n\r\n";
        send(socket, packet, address, port);
    }

    private static void send(MulticastSocket socket, String text,
                             InetAddress address, int port) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        socket.send(new DatagramPacket(bytes, bytes.length, address, port));
    }

    private static String headerValue(String message, String header) {
        String prefix = header.toLowerCase(Locale.US) + ":";
        for (String line : message.split("\\r?\\n")) {
            if (line.toLowerCase(Locale.US).startsWith(prefix)) {
                return line.substring(line.indexOf(':') + 1).trim();
            }
        }
        return null;
    }

    private static final class HttpRequest {
        String method;
        String path;
        String query;
        byte[] body;
        Map<String, String> headers = new HashMap<>();
    }

    private static HttpRequest readRequest(InputStream input) throws Exception {
        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
        int matched = 0;
        while (headerBytes.size() < 16 * 1024) {
            int value = input.read();
            if (value < 0) return null;
            headerBytes.write(value);
            if ((matched == 0 && value == '\r') || (matched == 2 && value == '\r')) matched++;
            else if ((matched == 1 && value == '\n') || (matched == 3 && value == '\n')) matched++;
            else matched = value == '\r' ? 1 : 0;
            if (matched == 4) break;
        }
        if (matched != 4) throw new java.io.IOException("HTTP headers too large or incomplete");
        String text = new String(headerBytes.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\\r\\n");
        if (lines.length == 0) return null;
        String[] first = lines[0].split(" ");
        if (first.length < 2) throw new java.io.IOException("Invalid HTTP request line");
        HttpRequest request = new HttpRequest();
        request.method = first[0].toUpperCase(Locale.US);
        java.net.URI uri = new java.net.URI(first[1]);
        request.path = uri.getPath() == null ? "/" : uri.getPath();
        request.query = uri.getRawQuery();
        int contentLength = 0;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String key = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
            String value = lines[i].substring(colon + 1).trim();
            request.headers.put(key, value);
            if ("content-length".equals(key)) {
                try { contentLength = Integer.parseInt(value); }
                catch (NumberFormatException ignored) { contentLength = 0; }
            }
        }
        if (contentLength < 0 || contentLength > 64 * 1024) {
            throw new java.io.IOException("Invalid HTTP content length");
        }
        request.body = new byte[contentLength];
        int offset = 0;
        while (offset < contentLength) {
            int count = input.read(request.body, offset, contentLength - offset);
            if (count < 0) throw new java.io.EOFException("Truncated HTTP body");
            offset += count;
        }
        return request;
    }

    private static Map<String, String> parseParameters(String query) {
        Map<String, String> result = new HashMap<>();
        if (query == null || query.isEmpty()) return result;
        for (String item : query.split("&")) {
            int equals = item.indexOf('=');
            String key = equals < 0 ? item : item.substring(0, equals);
            String value = equals < 0 ? "" : item.substring(equals + 1);
            result.put(decode(key), decode(value));
        }
        return result;
    }

    private static Map<String, String> parseBody(byte[] body) {
        if (body == null || body.length == 0) return Collections.emptyMap();
        String value = new String(body, StandardCharsets.UTF_8).trim();
        if (value.startsWith("{")) {
            try {
                org.json.JSONObject json = new org.json.JSONObject(value);
                Map<String, String> result = new HashMap<>();
                java.util.Iterator<String> keys = json.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    result.put(key, json.optString(key, ""));
                }
                return result;
            } catch (Exception ignored) { }
        }
        return parseParameters(value);
    }

    private static String decode(String value) {
        try { return URLDecoder.decode(value, "UTF-8"); }
        catch (Exception ignored) { return value; }
    }

    private static void respond(OutputStream output, int status, String reason,
                                String contentType, byte[] body, String extraHeaders)
            throws Exception {
        byte[] payload = body == null ? new byte[0] : body;
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Server: TestCast/0.1\r\n"
                + "Date: " + new java.text.SimpleDateFormat(
                        "EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).format(new java.util.Date()) + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Connection: close\r\n"
                + (extraHeaders == null ? "" : extraHeaders)
                + "\r\n";
        output.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        output.write(payload);
        output.flush();
    }

    private static String localIp() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback()) continue;
                Enumeration<InetAddress> addresses = network.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof java.net.Inet4Address && !address.isLoopbackAddress()
                            && !address.isLinkLocalAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        return "127.0.0.1";
    }

    private static String cleanXml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}