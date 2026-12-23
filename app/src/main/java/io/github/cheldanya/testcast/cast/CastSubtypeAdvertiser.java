package io.github.cheldanya.testcast.cast;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Adds Cast DNS-SD subtype PTR records on mDNS UDP/5353.
 *
 * Android's NsdManager advertises the base _googlecast._tcp service on all
 * supported versions. Some Android 14 builds do not expose subtype publishing,
 * so this responder answers subtype browse queries and periodically announces
 * the PTR records while leaving the base service/TLS listener to NsdManager.
 */
public final class CastSubtypeAdvertiser {
    private static final String TAG = "TestCast/MDNS";
    private static final int MDNS_PORT = 5353;
    private static final String MDNS_GROUP = "224.0.0.251";
    private static final String SERVICE_TYPE = "_googlecast._tcp.local";
    private static final String[] SUBTYPES = {
            "%9E5E7C8F47989526C9BCD95D24084F6F0B27C5ED",
            "0F5096E8",
            "674A0243",
            "233637DE"
    };

    private final String deviceId;
    private final Map<String, String> txt = new LinkedHashMap<>();
    private volatile String serviceName;
    private volatile String instanceName;
    private volatile MulticastSocket socket;
    private volatile boolean running;
    private Thread worker;
    private NetworkInterface networkInterface;
    private InetAddress ipv4Address;
    private String hostName;

    public CastSubtypeAdvertiser(String serviceName, String deviceId) {
        this.serviceName = cleanName(serviceName);
        String id = deviceId == null ? "" : deviceId.replace("-", "")
                .toUpperCase(Locale.US);
        this.deviceId = id.isEmpty()
                ? "00000000000000000000000000000000" : id;
        rebuildRecords();
    }

    public synchronized void start() {
        if (running) return;
        MulticastSocket candidate = null;
        try {
            networkInterface = chooseNetworkInterface();
            ipv4Address = chooseIpv4(networkInterface);
            if (ipv4Address == null) {
                Log.w(TAG, "No IPv4 address on multicast interface; subtype responder not started");
                return;
            }

            candidate = new MulticastSocket(null);
            candidate.setReuseAddress(true);
            candidate.setNetworkInterface(networkInterface);
            candidate.setTimeToLive(255);
            candidate.setSoTimeout(1000);
            candidate.bind(new InetSocketAddress(MDNS_PORT));
            candidate.joinGroup(new InetSocketAddress(
                    InetAddress.getByName(MDNS_GROUP), MDNS_PORT), networkInterface);
            socket = candidate;
            running = true;

            worker = new Thread(this::loop, "TestCast-mDNS-Subtypes");
            worker.setDaemon(true);
            worker.start();
            Log.i(TAG, "mDNS subtype responder active on UDP/" + MDNS_PORT
                    + " interface=" + networkInterface.getName()
                    + " address=" + ipv4Address.getHostAddress()
                    + " subtypes=" + subtypeNames());
        } catch (Exception error) {
            running = false;
            socket = null;
            if (candidate != null) candidate.close();
            Log.w(TAG, "Could not start mDNS subtype responder; NSD base service remains active",
                    error);
        }
    }

    public synchronized void setServiceName(String name) {
        String clean = cleanName(name);
        if (clean.equals(serviceName)) return;
        serviceName = clean;
        rebuildRecords();
        sendAnnouncement();
    }

    public synchronized void stop() {
        running = false;
        MulticastSocket current = socket;
        if (current != null) {
            try { sendPacket(current, buildAnnouncement(0), InetAddress.getByName(MDNS_GROUP), MDNS_PORT); }
            catch (Exception ignored) { }
            current.close();
        }
        socket = null;
        Thread thread = worker;
        worker = null;
        if (thread != null) thread.interrupt();
        Log.i(TAG, "mDNS subtype responder stopped");
    }

    private void rebuildRecords() {
        instanceName = serviceName + "." + SERVICE_TYPE;
        hostName = "testcast-" + deviceId.substring(0, Math.min(8, deviceId.length()))
                .toLowerCase(Locale.US) + ".local";
        txt.clear();
        txt.put("id", deviceId);
        txt.put("cd", deviceId);
        txt.put("ve", "05");
        txt.put("ca", "4101");
        txt.put("st", "0");
        txt.put("fn", serviceName);
        txt.put("md", "TestCast");
        txt.put("ic", "/setup/icon.png");
        txt.put("rmodel", "TestCast");
        txt.put("nf", "1");
        txt.put("rm", "");
        txt.put("rs", "");
        String mac = hardwareAddress(networkInterface);
        if (!mac.isEmpty()) txt.put("bs", mac);
    }

    private void loop() {
        long lastAnnouncement = 0L;
        byte[] buffer = new byte[9000];
        while (running) {
            MulticastSocket current = socket;
            if (current == null || current.isClosed()) break;
            long now = System.currentTimeMillis();
            if (now - lastAnnouncement >= 60_000L) {
                sendAnnouncement();
                lastAnnouncement = now;
            }
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                current.receive(packet);
                handleQuery(current, packet);
            } catch (SocketTimeoutException ignored) {
                // Periodic mDNS announcements are sent above.
            } catch (IOException error) {
                if (running) Log.w(TAG, "mDNS receive failed", error);
                break;
            }
        }
        running = false;
    }

    private void handleQuery(MulticastSocket current, DatagramPacket packet) {
        byte[] data = packet.getData();
        int length = packet.getLength();
        if (length < 12) return;
        int flags = readU16(data, packet.getOffset() + 2);
        if ((flags & 0x8000) != 0) return; // Ignore responses.
        int questions = readU16(data, packet.getOffset() + 4);
        if (questions <= 0 || questions > 32) return;

        int offset = packet.getOffset() + 12;
        int end = packet.getOffset() + length;
        for (int i = 0; i < questions; i++) {
            NameRead name = readName(data, offset, end);
            if (name == null || name.nextOffset + 4 > end) return;
            int type = readU16(data, name.nextOffset);
            int qclass = readU16(data, name.nextOffset + 2);
            offset = name.nextOffset + 4;

            String qname = name.value.toLowerCase(Locale.US);
            boolean unicast = (qclass & 0x8000) != 0;
            if (qname.contains("googlecast") || qname.contains("._sub.")) {
                Log.i(TAG, "mDNS query qname=" + qname + " qtype=" + type
                        + " from=" + packet.getAddress().getHostAddress()
                        + ":" + packet.getPort());
            }
            byte[] response = responseFor(qname, type);
            if (response == null) continue;
            try {
                InetAddress destination = unicast
                        ? packet.getAddress() : InetAddress.getByName(MDNS_GROUP);
                int destinationPort = unicast ? packet.getPort() : MDNS_PORT;
                sendPacket(current, response, destination, destinationPort);
                Log.i(TAG, "Answered Cast subtype browse " + qname + " type=" + type
                        + " unicast=" + unicast);
            } catch (Exception error) {
                Log.w(TAG, "Could not answer mDNS subtype query", error);
            }
        }
    }

    /**
     * The reference receiver advertises a finite set of subtype PTR records,
     * but a sender may browse any DNS-SD subtype under _googlecast._tcp.
     * Answer every syntactically valid subtype browse instead of maintaining
     * an allowlist that silently hides the receiver from new sender variants.
     */
    static boolean isGoogleCastSubtypeQuery(String qname) {
        if (qname == null) return false;
        String suffix = "._sub." + SERVICE_TYPE;
        String normalized = qname.toLowerCase(Locale.US);
        if (!normalized.endsWith(suffix)) return false;
        String label = normalized.substring(0, normalized.length() - suffix.length());
        if (label.length() < 2 || label.charAt(0) != '_'
                || label.indexOf('.') >= 0 || label.length() > 63) return false;
        for (int i = 1; i < label.length(); i++) {
            char ch = label.charAt(i);
            // DNS subtype labels are not restricted to hex identifiers:
            // the reference's first subtype itself begins with "%9E...".
            if (ch < '!' || ch > '~' || ch == '.') return false;
        }
        return true;
    }

    private byte[] responseFor(String qname, int type) {
        if ((type == 12 || type == 255) && isGoogleCastSubtypeQuery(qname)) {
            // NsdManager owns the base service and its SRV/TXT/A records.
            // We add only a PTR for the exact subtype requested by the sender.
            return buildPtrResponse(qname);
        }
        return null;
    }

    private byte[] buildAnnouncement(int ttl) {
        try {
            ByteArrayOutputStream out = header(0, SUBTYPES.length, 0);
            for (String subtype : SUBTYPES) {
                writePtr(out, "_" + subtype + "._sub." + SERVICE_TYPE, ttl);
            }
            return out.toByteArray();
        } catch (IOException error) {
            return new byte[0];
        }
    }

    private byte[] buildPtrResponse(String owner) {
        try {
            ByteArrayOutputStream out = header(0, 1, 0);
            writePtr(out, owner, 120);
            return out.toByteArray();
        } catch (IOException error) {
            return new byte[0];
        }
    }

    private byte[] buildDetailResponse(int type) {
        try {
            int answers = (type == 255) ? 2 : 1;
            ByteArrayOutputStream out = header(0, answers, 1);
            if (type == 16 || type == 255) writeTxt(out, 120);
            if (type == 33 || type == 255) writeSrv(out, 120);
            writeAddress(out, 120);
            return out.toByteArray();
        } catch (IOException error) {
            return new byte[0];
        }
    }

    private byte[] buildAddressResponse() {
        try {
            ByteArrayOutputStream out = header(0, 1, 0);
            writeAddress(out, 120);
            return out.toByteArray();
        } catch (IOException error) {
            return new byte[0];
        }
    }

    private static ByteArrayOutputStream header(int questions, int answers, int additionals)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeU16(out, 0);
        writeU16(out, 0x8400); // response + authoritative
        writeU16(out, questions);
        writeU16(out, answers);
        writeU16(out, 0);
        writeU16(out, additionals);
        return out;
    }

    private void writePtr(ByteArrayOutputStream out, String owner, int ttl)
            throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        writeName(data, instanceName);
        writeRecord(out, owner, 12, 1, ttl, data.toByteArray());
    }

    private void writeSrv(ByteArrayOutputStream out, int ttl) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        writeU16(data, 0);
        writeU16(data, 0);
        writeU16(data, CastServer.PORT);
        writeName(data, hostName);
        writeRecord(out, instanceName, 33, 0x8001, ttl, data.toByteArray());
    }

    private void writeTxt(ByteArrayOutputStream out, int ttl) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (Map.Entry<String, String> entry : txt.entrySet()) {
            byte[] value = (entry.getKey() + "=" + entry.getValue())
                    .getBytes(StandardCharsets.UTF_8);
            if (value.length > 255) continue;
            data.write(value.length);
            data.write(value);
        }
        writeRecord(out, instanceName, 16, 0x8001, ttl, data.toByteArray());
    }

    private void writeAddress(ByteArrayOutputStream out, int ttl) throws IOException {
        byte[] address = ipv4Address.getAddress();
        writeRecord(out, hostName, 1, 0x8001, ttl, address);
    }

    private static void writeRecord(ByteArrayOutputStream out, String name, int type,
                                    int recordClass, int ttl, byte[] data) throws IOException {
        writeName(out, name);
        writeU16(out, type);
        writeU16(out, recordClass);
        writeU32(out, ttl);
        writeU16(out, data.length);
        out.write(data);
    }

    private static void writeName(ByteArrayOutputStream out, String name) throws IOException {
        String normalized = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        for (String label : normalized.split("\\.")) {
            byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
            if (bytes.length == 0 || bytes.length > 63) throw new IOException("Invalid DNS label");
            out.write(bytes.length);
            out.write(bytes);
        }
        out.write(0);
    }

    private static NameRead readName(byte[] data, int start, int end) {
        StringBuilder value = new StringBuilder();
        int offset = start;
        int nextOffset = -1;
        int hops = 0;
        while (offset < end && hops++ < 128) {
            int length = data[offset++] & 0xff;
            if (length == 0) {
                if (nextOffset < 0) nextOffset = offset;
                return new NameRead(value.toString(), nextOffset);
            }
            if ((length & 0xc0) == 0xc0) {
                if (offset >= end) return null;
                int pointer = ((length & 0x3f) << 8) | (data[offset++] & 0xff);
                if (nextOffset < 0) nextOffset = offset;
                offset = pointer;
                continue;
            }
            if ((length & 0xc0) != 0 || offset + length > end) return null;
            if (value.length() > 0) value.append('.');
            value.append(new String(data, offset, length, StandardCharsets.UTF_8));
            offset += length;
        }
        return null;
    }

    private static int readU16(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
    }

    private static void writeU16(ByteArrayOutputStream out, int value) throws IOException {
        out.write((value >>> 8) & 0xff);
        out.write(value & 0xff);
    }

    private static void writeU32(ByteArrayOutputStream out, int value) throws IOException {
        out.write((value >>> 24) & 0xff);
        out.write((value >>> 16) & 0xff);
        out.write((value >>> 8) & 0xff);
        out.write(value & 0xff);
    }

    private void sendAnnouncement() {
        MulticastSocket current = socket;
        if (!running || current == null || current.isClosed()) return;
        try {
            sendPacket(current, buildAnnouncement(120),
                    InetAddress.getByName(MDNS_GROUP), MDNS_PORT);
        } catch (Exception error) {
            Log.w(TAG, "Could not send mDNS subtype announcement", error);
        }
    }

    private static void sendPacket(MulticastSocket socket, byte[] data,
                                   InetAddress address, int port) throws IOException {
        if (data.length == 0) return;
        socket.send(new DatagramPacket(data, data.length, address, port));
    }

    private static NetworkInterface chooseNetworkInterface() throws SocketException {
        NetworkInterface preferred = NetworkInterface.getByName("wlan0");
        if (isUsable(preferred)) return preferred;
        Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
        if (all != null) {
            for (NetworkInterface candidate : Collections.list(all)) {
                if (isUsable(candidate) && chooseIpv4(candidate) != null) return candidate;
            }
        }
        throw new SocketException("No active multicast network interface");
    }

    private static boolean isUsable(NetworkInterface candidate) {
        try {
            return candidate != null && candidate.isUp() && !candidate.isLoopback()
                    && candidate.supportsMulticast();
        } catch (SocketException error) {
            return false;
        }
    }

    private static InetAddress chooseIpv4(NetworkInterface candidate) {
        if (candidate == null) return null;
        Enumeration<InetAddress> addresses = candidate.getInetAddresses();
        while (addresses.hasMoreElements()) {
            InetAddress address = addresses.nextElement();
            if (address instanceof java.net.Inet4Address
                    && !address.isLoopbackAddress() && !address.isLinkLocalAddress()) {
                return address;
            }
        }
        return null;
    }

    private static String hardwareAddress(NetworkInterface candidate) {
        if (candidate == null) return "";
        try {
            byte[] address = candidate.getHardwareAddress();
            if (address == null || address.length == 0) return "";
            StringBuilder value = new StringBuilder();
            for (byte item : address) value.append(String.format(Locale.US, "%02X", item & 0xff));
            return value.toString();
        } catch (SocketException error) {
            return "";
        }
    }

    private static String cleanName(String name) {
        String result = name == null ? "TestCast" : name.trim();
        result = result.replaceAll("[^A-Za-z0-9 _.-]", "");
        if (result.isEmpty()) result = "TestCast";
        return result.length() > 50 ? result.substring(0, 50) : result;
    }

    private String subtypeNames() {
        List<String> names = new ArrayList<>();
        for (String subtype : SUBTYPES) names.add("_" + subtype + "._sub");
        return names.toString();
    }

    private static final class NameRead {
        final String value;
        final int nextOffset;

        NameRead(String value, int nextOffset) {
            this.value = value;
            this.nextOffset = nextOffset;
        }
    }
}
