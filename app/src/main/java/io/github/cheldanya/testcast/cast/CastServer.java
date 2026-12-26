package io.github.cheldanya.testcast.cast;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.BindException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.github.cheldanya.testcast.runtime.PortReclaimer;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/** Cast V2 TLS endpoint on TCP/8009. */
public final class CastServer {
    private static final String TAG = "TestCast/Transport";
    public static final int PORT = 8009;
    public static final String RECEIVER_ID = "receiver-0";

    private static final String CONNECTION = "urn:x-cast:com.google.cast.tp.connection";
    private static final String HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String DEVICE_AUTH = "urn:x-cast:com.google.cast.tp.deviceauth";
    private static final String SYSTEM = "urn:x-cast:com.google.cast.system";
    private static final String RECEIVER = "urn:x-cast:com.google.cast.receiver";
    private static final String DISCOVERY = "urn:x-cast:com.google.cast.receiver.discovery";
    private static final String MEDIA = "urn:x-cast:com.google.cast.media";
    private static final String CONNECT_SDK = "urn:x-cast:com.connectsdk";
    private static final String YOUTUBE_MDX = "urn:x-cast:com.google.youtube.mdx";
    private static final String DEFAULT_MEDIA_RECEIVER = "CC1AD845";
    private static final Set<String> YOUTUBE_APP_IDS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("YouTube", "233637DE", "2DB7CC49", "D6EE3348",
                    "0354A290", "CFE7FEDA")));

    private final Context context;
    private final CastSessionRouter sessionRouter;
    private final String deviceName;
    private final String deviceId;
    private final Runnable showPlaybackSurface;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService clients = Executors.newCachedThreadPool();
    private final Map<String, DataOutputStream> senderOutputs =
            Collections.synchronizedMap(new HashMap<>());
    private final Set<Socket> sockets =
            Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private volatile SSLServerSocket listener;
    private volatile CastTlsIdentity.Identity activeIdentity;
    private volatile Thread acceptThread;
    private volatile ScheduledExecutorService statusTimer;
    private volatile ApplicationSession application;
    private final Map<String, SenderMediaContext> senderMediaContexts = new ConcurrentHashMap<>();
    private static final long SENDER_MEDIA_CONTEXT_TTL_MS = 120_000L;

    private static final class SenderMediaContext {
        final Map<String, String> headers;
        final String pageUrl;
        final long updatedAtMs;

        SenderMediaContext(Map<String, String> headers, String pageUrl, long updatedAtMs) {
            this.headers = Collections.unmodifiableMap(new HashMap<>(headers));
            this.pageUrl = pageUrl == null ? "" : pageUrl;
            this.updatedAtMs = updatedAtMs;
        }
    }

    private static final class ApplicationSession {
        final String appId;
        final String displayName;
        final String sessionId = UUID.randomUUID().toString();
        // A number of real senders (including Web Video Caster and Chrome builds)
        // address the app channel by sessionId. Keep the advertised transportId
        // identical so both protocol identifiers resolve to the same Cast route.
        final String transportId = sessionId;
        final String launchingSenderId;

        ApplicationSession(String appId, String senderId) {
            this.appId = appId;
            this.displayName = displayNameFor(appId);
            this.launchingSenderId = senderId;
        }
    }

    public CastServer(Context context, CastSessionRouter sessionRouter,
                      String deviceName, String deviceId) {
        this(context, sessionRouter, deviceName, deviceId, null);
    }

    public CastServer(Context context, CastSessionRouter sessionRouter,
                      String deviceName, String deviceId, Runnable showPlaybackSurface) {
        this.context = context.getApplicationContext();
        this.sessionRouter = sessionRouter;
        this.deviceName = deviceName == null || deviceName.trim().isEmpty()
                ? "TestCast" : deviceName.trim();
        this.deviceId = deviceId == null ? "" : deviceId;
        this.showPlaybackSurface = showPlaybackSurface;
    }

    private static boolean hasPlayableMediaUrl(JSONObject media) {
        return !CastMediaController.resolvePlayableUrl(media).isEmpty()
                && !CastMediaController.containsYouTubePage(media);
    }

    private void requestPlaybackSurface() {
        Runnable action = showPlaybackSurface;
        if (action == null) return;
        try {
            action.run();
        } catch (RuntimeException error) {
            Log.e(TAG, "Could not request the Cast playback surface", error);
        }
    }

    public synchronized void start() throws Exception {
        if (running.get()) return;
        CastTlsIdentity.Identity identity =
                CastTlsIdentity.loadOrCreate(context, deviceName);
        SSLServerSocket socket = createConfiguredListener(identity);
        activeIdentity = identity;
        listener = socket;
        running.set(true);

        statusTimer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "TestCast-Cast-Status");
            thread.setDaemon(true);
            return thread;
        });
        statusTimer.scheduleAtFixedRate(this::sendPlaybackTick, 1, 1, TimeUnit.SECONDS);
        statusTimer.scheduleAtFixedRate(this::refreshCredentialWindow, 30, 30, TimeUnit.SECONDS);

        acceptThread = new Thread(this::acceptLoop, "TestCast-Cast-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "Cast V2 listener active on TCP/" + PORT);
    }

    private SSLServerSocket createConfiguredListener(CastTlsIdentity.Identity identity)
            throws Exception {
        SSLServerSocket socket = createBoundListener(identity);
        socket.setNeedClientAuth(false);
        List<String> enabledProtocols = new ArrayList<>();
        List<String> supportedProtocols =
                java.util.Arrays.asList(socket.getSupportedProtocols());
        for (String candidate : new String[]{"TLSv1.3", "TLSv1.2"}) {
            if (supportedProtocols.contains(candidate)) enabledProtocols.add(candidate);
        }
        if (enabledProtocols.isEmpty()) {
            try { socket.close(); } catch (IOException ignored) { }
            throw new IllegalStateException("Neither TLS 1.3 nor TLS 1.2 is supported for Cast");
        }
        socket.setEnabledProtocols(enabledProtocols.toArray(new String[0]));
        Log.i(TAG, "Cast TLS compatibility profile enabled: " + enabledProtocols);
        Log.i(TAG, "Cast TLS enabled cipher suites=" + java.util.Arrays.toString(socket.getEnabledCipherSuites()));
        Log.i(TAG, "Cast TLS supported cipher suites=" + java.util.Arrays.toString(socket.getSupportedCipherSuites()));
        return socket;
    }

    private synchronized void refreshCredentialWindow() {
        CastTlsIdentity.Identity currentIdentity = activeIdentity;
        if (!running.get() || currentIdentity == null
                || !currentIdentity.isCredentialWindowStale()) return;
        try {
            CastTlsIdentity.Identity replacementIdentity =
                    CastTlsIdentity.loadOrCreate(context, deviceName);
            SSLServerSocket replacementListener = createUnboundConfiguredListener(replacementIdentity);
            SSLServerSocket previousListener = listener;

            // Release TCP/8009 before binding the replacement socket. The accept
            // loop waits briefly while listener == null and then continues on the
            // replacement without destroying the shared client executor.
            listener = null;
            if (previousListener != null) {
                try { previousListener.close(); } catch (IOException ignored) { }
            }
            for (Socket socket : sockets) {
                try { socket.close(); } catch (IOException ignored) { }
            }
            sockets.clear();
            senderOutputs.clear();
            senderMediaContexts.clear();
            application = null;
            sessionRouter.closeSession();

            try {
                replacementListener.bind(new java.net.InetSocketAddress(
                        InetAddress.getByName("0.0.0.0"), PORT), 32);
            } catch (BindException conflict) {
                try { replacementListener.close(); } catch (IOException ignored) { }
                if (!PortReclaimer.reclaimTcp(PORT)) throw conflict;
                replacementListener = createUnboundConfiguredListener(replacementIdentity);
                replacementListener.bind(new java.net.InetSocketAddress(
                        InetAddress.getByName("0.0.0.0"), PORT), 32);
            }
            activeIdentity = replacementIdentity;
            listener = replacementListener;
            Log.i(TAG, "Precomputed Cast credential window rotated; TLS listener now uses window "
                    + (replacementIdentity.credentialWindowIndexForLog() + 1));
        } catch (Exception error) {
            Log.e(TAG, "Could not rotate precomputed Cast TLS identity at date-window boundary", error);
        }
    }

    private SSLServerSocket createUnboundConfiguredListener(
            CastTlsIdentity.Identity identity) throws Exception {
        SSLServerSocket socket = (SSLServerSocket) identity.createSslContext()
                .getServerSocketFactory().createServerSocket();
        socket.setReuseAddress(true);
        socket.setNeedClientAuth(false);
        List<String> enabledProtocols = new ArrayList<>();
        List<String> supportedProtocols =
                java.util.Arrays.asList(socket.getSupportedProtocols());
        for (String candidate : new String[]{"TLSv1.3", "TLSv1.2"}) {
            if (supportedProtocols.contains(candidate)) enabledProtocols.add(candidate);
        }
        if (enabledProtocols.isEmpty()) {
            try { socket.close(); } catch (IOException ignored) { }
            throw new IllegalStateException("Neither TLS 1.3 nor TLS 1.2 is supported for Cast");
        }
        socket.setEnabledProtocols(enabledProtocols.toArray(new String[0]));
        return socket;
    }

    private SSLServerSocket createBoundListener(CastTlsIdentity.Identity identity)
            throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            SSLServerSocket candidate = (SSLServerSocket) identity.createSslContext()
                    .getServerSocketFactory().createServerSocket();
            candidate.setReuseAddress(true);
            try {
                candidate.bind(new java.net.InetSocketAddress(
                        InetAddress.getByName("0.0.0.0"), PORT), 32);
                return candidate;
            } catch (BindException conflict) {
                try { candidate.close(); } catch (IOException ignored) { }
                if (attempt != 0 || !PortReclaimer.reclaimTcp(PORT)) throw conflict;
                Log.w(TAG, "Reclaimed a third-party TCP/" + PORT
                        + " owner; retrying Cast listener bind");
            }
        }
        throw new BindException("TCP/" + PORT + " remains occupied");
    }

    public synchronized void stop() {
        // Publish the last IDLE media status while sender sockets are still writable.
        closePlaybackSessionFromReceiver();
        running.set(false);
        activeIdentity = null;
        SSLServerSocket current = listener;
        listener = null;
        if (current != null) {
            try { current.close(); } catch (IOException ignored) { }
        }
        for (Socket socket : sockets) {
            try { socket.close(); } catch (IOException ignored) { }
        }
        sockets.clear();
        senderOutputs.clear();
        senderMediaContexts.clear();

        Thread thread = acceptThread;
        acceptThread = null;
        if (thread != null) thread.interrupt();
        ScheduledExecutorService timer = statusTimer;
        statusTimer = null;
        if (timer != null) timer.shutdownNow();
        clients.shutdownNow();
        application = null;
        Log.i(TAG, "Cast V2 listener stopped");
    }

    /** Close playback from the TV UI and publish the final media IDLE state first. */
    public void closePlaybackSessionFromReceiver() {
        String sourceId = activeTransportId();
        List<String> frames = sessionRouter.closeSession();
        if (frames.isEmpty()) return;
        try {
            deliverRouterFrames(frames, null, sourceId);
            Log.i(TAG, "Published final Cast MEDIA_STATUS IDLE to connected senders");
        } catch (Exception error) {
            Log.w(TAG, "Could not publish final Cast media status", error);
        }
    }

    public boolean isRunning() {
        return running.get() && listener != null && !listener.isClosed();
    }

    public void onPlaybackChanged(io.github.cheldanya.testcast.playback.PlaybackEngine.State state,
                                  String errorMessage) {
        if (!running.get()) {
            sessionRouter.onPlaybackChanged(state, errorMessage);
            return;
        }
        try {
            deliverRouterFrames(sessionRouter.onPlaybackChanged(state, errorMessage), null, activeTransportId());
        } catch (Exception error) {
            Log.w(TAG, "Could not publish playback state", error);
        }
    }

    private void sendPlaybackTick() {
        if (!running.get()) return;
        try {
            deliverRouterFrames(sessionRouter.tick(), null, activeTransportId());
        } catch (Exception error) {
            Log.w(TAG, "Could not publish Cast status tick", error);
        }
    }

    private void deliverRouterFrames(List<String> encoded, DataOutputStream fallback, String sourceId)
            throws Exception {
        for (String value : encoded) {
            JSONObject envelope = new JSONObject(value);
            String destination = envelope.optString("senderId", "");
            String namespace = envelope.optString("namespace", MEDIA);
            String payload = envelope.optString("data", "");
            if (destination.isEmpty()) continue;
            CastV2Message message =
                    CastV2Message.stringMessage(sourceId, destination, namespace, payload);
            DataOutputStream target = senderOutputs.get(destination);
            if (target == null && fallback != null) target = fallback;
            if (target != null) write(target, message);
        }
    }

    private static void write(DataOutputStream output, CastV2Message message) throws IOException {
        synchronized (output) {
            CastV2Message.writeFrame(output, message);
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            SSLServerSocket acceptingListener;
            CastTlsIdentity.Identity identity;
            synchronized (this) {
                acceptingListener = listener;
                identity = activeIdentity;
            }
            if (acceptingListener == null || identity == null) {
                try { Thread.sleep(25L); }
                catch (InterruptedException interrupted) {
                    if (!running.get()) break;
                }
                continue;
            }
            try {
                Socket accepted = acceptingListener.accept();
                sockets.add(accepted);
                clients.execute(() -> handleClient((SSLSocket) accepted, identity));
            } catch (IOException error) {
                if (!running.get()) break;
                if (acceptingListener != listener) continue;
                Log.e(TAG, "Cast accept failed", error);
                break;
            } catch (RuntimeException error) {
                if (running.get()) Log.e(TAG, "Cast client executor failed", error);
                break;
            }
        }
    }

    private boolean removeSenderOutputIfCurrent(String sender, DataOutputStream expected) {
        synchronized (senderOutputs) {
            if (senderOutputs.get(sender) != expected) return false;
            senderOutputs.remove(sender);
            return true;
        }
    }

    private void handleClient(SSLSocket socket, CastTlsIdentity.Identity identity) {
        String peer = String.valueOf(socket.getRemoteSocketAddress());
        Set<String> clientSenders =
                Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
        DataOutputStream output = null;
        try (SSLSocket client = socket;
             DataInputStream input = new DataInputStream(client.getInputStream())) {
            output = new DataOutputStream(client.getOutputStream());
            client.setSoTimeout(20_000);
            client.setTcpNoDelay(true);
            client.setKeepAlive(true);
            client.addHandshakeCompletedListener(event -> Log.i(TAG,
                    "TLS handshake completed from " + peer
                            + " protocol=" + event.getSession().getProtocol()
                            + " cipher=" + event.getCipherSuite()));
            Log.i(TAG, "TLS handshake begin from " + peer
                    + " enabledProtocols=" + java.util.Arrays.toString(client.getEnabledProtocols())
                    + " enabledCipherSuites=" + java.util.Arrays.toString(client.getEnabledCipherSuites())
                    + " sessionProtocolBefore=" + client.getSession().getProtocol());
            client.startHandshake();
            Log.i(TAG, "TLS session accepted from " + peer
                    + " protocol=" + client.getSession().getProtocol()
                    + " cipher=" + client.getSession().getCipherSuite());
            byte[] frame;
            while (running.get() && (frame = CastV2Message.readFrame(input)) != null) {
                CastV2Message incoming = CastV2Message.decode(frame);
                Log.i(TAG, "RX src=" + incoming.sourceId + " dst=" + incoming.destinationId
                        + " ns=" + incoming.namespace + " bytes=" + frame.length);
                if (!incoming.sourceId.isEmpty()) {
                    senderOutputs.put(incoming.sourceId, output);
                    clientSenders.add(incoming.sourceId);
                }
                List<CastV2Message> responses =
                        handleMessage(incoming, identity, output, clientSenders);
                for (CastV2Message response : responses) {
                    DataOutputStream target = senderOutputs.get(response.destinationId);
                    if (target == null && response.destinationId.equals(incoming.sourceId)) {
                        target = output;
                    }
                    if (target != null) write(target, response);
                }
            }
        } catch (Exception error) {
            if (running.get()) {
                Throwable cause = error;
                int depth = 0;
                while (cause != null && depth < 8) {
                    Log.e(TAG, "Cast transport failure peer=" + peer
                            + " cause[" + depth + "]=" + cause.getClass().getName()
                            + ": " + cause.getMessage());
                    cause = cause.getCause();
                    depth++;
                }
                Log.w(TAG, "Cast session closed from " + peer + ": "
                        + error.getClass().getSimpleName() + ": " + error.getMessage(), error);
            }
        } finally {
            for (String sender : clientSenders) {
                // A reconnect may already have replaced this socket for the same
                // logical senderId. Never let the old socket tear down the new session.
                if (removeSenderOutputIfCurrent(sender, output)) {
                    senderMediaContexts.remove(sender);
                    handleSenderTransportClosed(sender, "socket-disconnected");
                } else {
                    Log.i(TAG, "Ignoring stale socket close for sender=" + sender);
                }
            }
            sockets.remove(socket);
        }
    }

    private List<CastV2Message> handleMessage(CastV2Message incoming,
                                               CastTlsIdentity.Identity identity,
                                               DataOutputStream output,
                                               Set<String> clientSenders) {
        List<CastV2Message> replies = new ArrayList<>();
        String sender = incoming.sourceId;
        String namespace = incoming.namespace;
        String payload = incoming.payloadUtf8 == null ? "" : incoming.payloadUtf8;

        try {
            if (DEVICE_AUTH.equals(namespace)) {
                if (incoming.payloadType != CastV2Message.PAYLOAD_BINARY) return replies;
                byte[] auth = identity.createDeviceAuthResponse(incoming.payloadBinary);
                replies.add(CastV2Message.binaryMessage(RECEIVER_ID, sender, DEVICE_AUTH, auth));
                Log.i(TAG, "Device-auth challenge answered with local receiver certificate"
                        + " (payloadBytes=" + (incoming.payloadBinary == null ? 0
                        : incoming.payloadBinary.length) + ")");
                return replies;
            }

            JSONObject request = parseJson(payload);
            String commandType = request.optString("type", "");
            if (!commandType.isEmpty()) {
                Log.i(TAG, "Cast command type=" + commandType + " appRoute="
                        + incoming.destinationId + " requestId="
                        + request.optInt("requestId", 0));
            }
            if ("LOAD".equals(commandType)) {
                payload = mergeSenderMediaContext(sender, payload);
                request = parseJson(payload);
                JSONObject media = request.optJSONObject("media");
                String contentId = media == null ? "" : media.optString("contentId", "");
                String resolvedUrl = CastMediaController.resolvePlayableUrl(media);
                Map<String, String> headers = CastMediaController.extractRequestHeaders(request, media);
                String pageUrl = CastMediaController.extractFallbackPageUrl(
                        request, media, resolvedUrl, headers);
                Log.i(TAG, "LOAD contentId=" + describeMediaUrl(contentId)
                        + " resolved=" + describeMediaUrl(resolvedUrl)
                        + " page=" + describeMediaUrl(pageUrl)
                        + " headerNames=" + headers.keySet()
                        + " senderUA=" + headers.containsKey("User-Agent")
                        + " senderCookie=" + headers.containsKey("Cookie")
                        + " pageContext=" + !pageUrl.isEmpty()
                        + " mime=" + (media == null ? "" : media.optString("contentType", ""))
                        + " customDataKeys=" + jsonKeys(media == null
                                ? null : media.optJSONObject("customData")));
            }
            if (HEARTBEAT.equals(namespace)) {
                if ("PING".equals(request.optString("type"))) {
                    replies.add(text(responseSourceId(incoming), sender, HEARTBEAT, new JSONObject().put("type", "PONG").toString()));
                }
                return replies;
            }

            if (!MEDIA.equals(namespace) && !RECEIVER.equals(namespace)
                    && !CONNECTION.equals(namespace)
                    && ("STOP".equals(commandType) || "CLOSE".equals(commandType))) {
                boolean accepted = stopSessionForSender(sender, request.optString("sessionId", ""),
                        "other-namespace-" + commandType, "STOP".equals(commandType));
                Log.i(TAG, "Sender " + commandType + " on namespace=" + namespace
                        + " sender=" + sender + " accepted=" + accepted);
                return replies;
            }

            if (CONNECTION.equals(namespace)) {
                String type = request.optString("type");
                if ("CONNECT".equals(type)) {
                    Log.i(TAG, "Sender CONNECT src=" + sender + " dst=" + incoming.destinationId
                            + " appId=" + (application == null ? "<none>" : application.appId));
                    notifySenderConnected(sender);
                    replies.add(text(responseSourceId(incoming), sender, CONNECTION, new JSONObject().put("type", "CONNECTED").toString()));
                } else if ("CLOSE".equals(type) || "STOP".equals(type)) {
                    boolean currentConnection = removeSenderOutputIfCurrent(sender, output);
                    clientSenders.remove(sender);
                    Log.i(TAG, "Sender " + type + " ns=" + namespace
                            + " sender=" + sender + " currentConnection=" + currentConnection);
                    if (currentConnection) {
                        if ("STOP".equals(type)) {
                            stopSessionForSender(sender, "", "connection-STOP", true);
                        } else {
                            handleSenderTransportClosed(sender, "connection-close");
                        }
                    } else {
                        Log.i(TAG, "Ignoring stale sender " + type + " for " + sender);
                    }
                }
                return replies;
            }

            if (RECEIVER.equals(namespace) || SYSTEM.equals(namespace)) {
                String type = request.optString("type");
                int requestId = request.optInt("requestId", 0);
                if ("GET_APP_AVAILABILITY".equals(type)) {
                    replies.add(appAvailability(incoming, request));
                } else if ("GET_STATUS".equals(type)) {
                    replies.add(receiverStatus(sender, requestId));
                } else if (RECEIVER.equals(namespace) && "LAUNCH".equals(type)) {
                    String appId = request.optString("appId", "");
                    Log.i(TAG, "Receiver LAUNCH appId=" + appId + " sender=" + sender);
                    if (isSupportedApp(appId)) {
                        application = new ApplicationSession(appId, sender);
                        // Mirror the platform receiver's launch handshake: publish the
                        // running application route, acknowledge LAUNCH, then answer the
                        // launch request with the same route. Some senders disconnect if
                        // they receive only the acknowledgement before the app status.
                        replies.add(receiverStatus(sender, 0));
                        JSONObject launchStatus = new JSONObject()
                                .put("responseType", "LAUNCH_STATUS")
                                .put("type", "LAUNCH_STATUS")
                                .put("launchRequestId", requestId)
                                .put("status", "USER_ALLOWED");
                        replies.add(text(responseSourceId(incoming), sender,
                                RECEIVER, launchStatus.toString()));
                        replies.add(receiverStatus(sender, requestId));
                    } else {
                        JSONObject error = new JSONObject()
                                .put("responseType", "LAUNCH_ERROR")
                                .put("type", "LAUNCH_ERROR")
                                .put("requestId", requestId)
                                .put("reason", "NOT_FOUND");
                        replies.add(text(sender, RECEIVER, error.toString()));
                    }
                } else if (RECEIVER.equals(namespace)
                        && ("STOP".equals(type) || "CLOSE".equals(type))) {
                    String sessionId = request.optString("sessionId", "");
                    boolean accepted = stopSessionForSender(sender, sessionId, "receiver-" + type, true);
                    Log.i(TAG, "Receiver " + type + " sender=" + sender
                            + " sessionId=" + sessionId + " accepted=" + accepted);
                    replies.add(receiverStatus(sender, requestId));
                } else if (RECEIVER.equals(namespace) && "GET_DEVICE_INFO".equals(type)) {
                    replies.add(text(sender, RECEIVER, deviceInfo(requestId).toString()));
                }
                return replies;
            }

            if (DISCOVERY.equals(namespace)) {
                if ("GET_APP_AVAILABILITY".equals(request.optString("type"))) {
                    JSONObject availability = new JSONObject();
                    JSONArray appIds = request.optJSONArray("appId");
                    if (appIds != null) {
                        for (int i = 0; i < appIds.length(); i++) {
                            String appId = appIds.optString(i);
                            availability.put(appId, isSupportedApp(appId)
                                    ? "APP_AVAILABLE" : "APP_UNAVAILABLE");
                        }
                    }
                    JSONObject response = new JSONObject()
                            .put("responseType", "GET_APP_AVAILABILITY")
                            .put("type", "APP_AVAILABILITY")
                            .put("requestId", request.optInt("requestId", 0))
                            .put("availability", availability);
                    replies.add(text(sender, DISCOVERY, response.toString()));
                }
                return replies;
            }

            if (MEDIA.equals(namespace)) {
                JSONObject mediaRequest = parseJson(payload);
                if ("LOAD".equals(mediaRequest.optString("type", ""))) {
                    JSONObject media = mediaRequest.optJSONObject("media");
                    if (hasPlayableMediaUrl(media)) {
                        if (!sessionRouter.isSessionActive()) {
                            Log.i(TAG, "Cast media LOAD has a playable URL; requesting TV playback surface");
                            requestPlaybackSurface();
                        } else {
                            Log.i(TAG, "Cast media session already active; reusing TV playback surface");
                        }
                    } else {
                        Log.w(TAG, "Ignoring playback surface request for LOAD without an HTTP(S) URL");
                    }
                }
                JSONObject envelope = new JSONObject()
                        .put("namespace", namespace)
                        .put("senderId", sender)
                        .put("data", payload);
                deliverRouterFrames(sessionRouter.onEnvelope(envelope.toString()), output, responseSourceId(incoming));
                return replies;
            }

            if (CONNECT_SDK.equals(namespace)) {
                JSONObject customMessage = parseJson(payload);
                rememberSenderMediaContext(sender, customMessage);
                Map<String, String> contextHeaders =
                        CastMediaController.extractRequestHeaders(customMessage, null);
                String contextPage = CastMediaController.extractFallbackPageUrl(
                        customMessage, null, "", contextHeaders);
                Log.i(TAG, "ConnectSDK channel message sender=" + sender
                        + " type=" + customMessage.optString("type", "<none>")
                        + " keys=" + jsonKeys(customMessage)
                        + " page=" + describeMediaUrl(contextPage)
                        + " headerNames=" + contextHeaders.keySet()
                    + " senderUA=" + contextHeaders.containsKey("User-Agent")
                    + " senderCookie=" + contextHeaders.containsKey("Cookie"));
                return replies;
            }

            if (YOUTUBE_MDX.equals(namespace)) {
                String type = request.optString("type");
                if ("getMdxSessionStatus".equalsIgnoreCase(type)
                        || "GET_STATUS".equalsIgnoreCase(type)) {
                    JSONObject status = new JSONObject()
                            .put("type", "mdxSessionStatus")
                            .put("status", "idle")
                            .put("requestId", request.optInt("requestId", 0));
                    replies.add(text(responseSourceId(incoming), sender, YOUTUBE_MDX, status.toString()));
                }
            } else if (!namespace.isEmpty()
                    && !HEARTBEAT.equals(namespace)
                    && !CONNECTION.equals(namespace)
                    && !RECEIVER.equals(namespace)
                    && !SYSTEM.equals(namespace)
                    && !DISCOVERY.equals(namespace)
                    && !MEDIA.equals(namespace)
                    && !CONNECT_SDK.equals(namespace)
                    && !YOUTUBE_MDX.equals(namespace)) {
                ApplicationSession current = application;
                Log.w(TAG, "Unhandled app namespace=" + namespace
                        + " sender=" + sender + " appId="
                        + (current == null ? "<none>" : current.appId));
            }
        } catch (Exception error) {
            Log.w(TAG, "Could not handle " + namespace + " message", error);
        }
        return replies;
    }

    /**
     * Treats an explicit sender stop or transport close as authoritative only
     * when it belongs to the app launcher or the sender that loaded the active media.
     */
    private boolean stopSessionForSender(String sender, String sessionId, String reason,
                                         boolean authoritativeReceiverStop) {
        ApplicationSession current = application;
        boolean ownsApplication = current != null
                && (sender.equals(current.launchingSenderId)
                || (!sessionId.isEmpty() && current.sessionId.equals(sessionId)));
        boolean ownsPlayback = sessionRouter.isActiveSessionSender(sender);
        boolean hasSession = current != null || sessionRouter.isSessionActive();
        // Receiver-level STOP is the user's explicit "stop casting" command. Some
        // senders issue it from a control channel whose sourceId differs from LAUNCH/LOAD.
        boolean accepted = ownsApplication || ownsPlayback
                || (authoritativeReceiverStop && hasSession);
        Log.i(TAG, "Cast stop request reason=" + reason + " sender=" + sender
                + " appOwner=" + ownsApplication + " mediaOwner=" + ownsPlayback
                + " hasSession=" + hasSession + " accepted=" + accepted);
        if (!accepted) return false;
        senderMediaContexts.remove(sender);
        String sourceId = activeTransportId();
        List<String> closedFrames = sessionRouter.closeSession();
        if (ownsApplication || ownsPlayback || (authoritativeReceiverStop && current != null)) application = null;
        try {
            deliverRouterFrames(closedFrames, null, sourceId);
        } catch (Exception error) {
            Log.w(TAG, "Could not publish final Cast media status after " + reason, error);
        }
        return true;
    }

    private void handleSenderTransportClosed(String sender, String reason) {
        senderMediaContexts.remove(sender);
        if (!stopSessionForSender(sender, "", reason, false)) {
            notifySenderDisconnected(sender);
        }
    }

    private void rememberSenderMediaContext(String sender, JSONObject message) {
        if (sender == null || sender.isEmpty() || message == null) return;
        Map<String, String> incomingHeaders =
                CastMediaController.extractRequestHeaders(message, null);
        String incomingPage = CastMediaController.extractFallbackPageUrl(
                message, null, "", incomingHeaders);
        if (incomingHeaders.isEmpty() && incomingPage.isEmpty()) return;
        SenderMediaContext previous = senderMediaContexts.get(sender);
        LinkedHashMap<String, String> merged = new LinkedHashMap<>();
        String page = "";
        if (previous != null
                && System.currentTimeMillis() - previous.updatedAtMs <= SENDER_MEDIA_CONTEXT_TTL_MS) {
            merged.putAll(previous.headers);
            page = previous.pageUrl;
        }
        merged.putAll(incomingHeaders);
        if (!incomingPage.isEmpty()) page = incomingPage;
        senderMediaContexts.put(sender, new SenderMediaContext(
                merged, page, System.currentTimeMillis()));
    }

    private String mergeSenderMediaContext(String sender, String payload) {
        SenderMediaContext context = senderMediaContexts.get(sender);
        if (context == null) return payload;
        if (System.currentTimeMillis() - context.updatedAtMs > SENDER_MEDIA_CONTEXT_TTL_MS) {
            senderMediaContexts.remove(sender);
            return payload;
        }
        try {
            JSONObject request = new JSONObject(payload);
            if (!"LOAD".equals(request.optString("type", ""))) return payload;
            JSONObject media = request.optJSONObject("media");
            if (media == null) return payload;
            Map<String, String> merged = new LinkedHashMap<>(context.headers);
            merged.putAll(CastMediaController.extractRequestHeaders(request, media));
            String resolved = CastMediaController.resolvePlayableUrl(media);
            String page = CastMediaController.extractFallbackPageUrl(request, media, resolved, merged);
            if (page.isEmpty()) page = context.pageUrl;
            if (!merged.isEmpty() || !page.isEmpty()) {
                JSONObject customData = media.optJSONObject("customData");
                if (customData == null) customData = new JSONObject();
                if (!merged.isEmpty()) {
                    JSONObject headers = new JSONObject();
                    for (Map.Entry<String, String> header : merged.entrySet()) {
                        headers.put(header.getKey(), header.getValue());
                    }
                    customData.put("headers", headers);
                }
                if (!page.isEmpty()) customData.put("pageUrl", page);
                media.put("customData", customData);
                request.put("media", media);
                Log.i(TAG, "Applied sender media context sender=" + sender
                        + " page=" + describeMediaUrl(page)
                        + " headerNames=" + merged.keySet());
                return request.toString();
            }
        } catch (JSONException error) {
            Log.w(TAG, "Could not merge sender media context", error);
        }
        return payload;
    }

    private void notifySenderConnected(String sender) {
        try {
            JSONObject data = new JSONObject()
                    .put("type", "senderconnected").put("senderId", sender);
            JSONObject envelope = new JSONObject()
                    .put("namespace", SYSTEM).put("senderId", RECEIVER_ID)
                    .put("data", data.toString());
            sessionRouter.onEnvelope(envelope.toString());
        } catch (JSONException ignored) { }
    }

    private void notifySenderDisconnected(String sender) {
        try {
            JSONObject data = new JSONObject()
                    .put("type", "senderdisconnected").put("senderId", sender);
            JSONObject envelope = new JSONObject()
                    .put("namespace", SYSTEM).put("senderId", RECEIVER_ID)
                    .put("data", data.toString());
            sessionRouter.onEnvelope(envelope.toString());
        } catch (JSONException ignored) { }
    }

    private CastV2Message appAvailability(CastV2Message incoming, JSONObject request)
            throws JSONException {
        JSONObject availability = new JSONObject();
        JSONArray appIds = request.optJSONArray("appId");
        if (appIds != null) {
            for (int i = 0; i < appIds.length(); i++) {
                String appId = appIds.optString(i);
                availability.put(appId, isSupportedApp(appId)
                        ? "APP_AVAILABLE" : "APP_UNAVAILABLE");
            }
        }
        JSONObject response = new JSONObject()
                .put("responseType", "GET_APP_AVAILABILITY")
                .put("type", "APP_AVAILABILITY")
                .put("requestId", request.optInt("requestId", 0))
                .put("availability", availability);
        return text(responseSourceId(incoming), incoming.sourceId,
                incoming.namespace, response.toString());
    }

    private CastV2Message receiverStatus(String sender, int requestId) throws JSONException {
        JSONObject status = new JSONObject();
        JSONArray applications = new JSONArray();
        ApplicationSession current = application;
        if (current != null) {
            JSONArray namespaces = new JSONArray()
                    .put(new JSONObject().put("name", CONNECTION))
                    .put(new JSONObject().put("name", HEARTBEAT))
                    .put(new JSONObject().put("name", MEDIA))
                    .put(new JSONObject().put("name", CONNECT_SDK));
            if (isYouTubeAppId(current.appId)) {
                namespaces.put(new JSONObject().put("name", YOUTUBE_MDX));
            }
            JSONObject app = new JSONObject()
                    .put("appId", current.appId)
                    .put("displayName", current.displayName)
                    .put("isIdleScreen", false)
                    .put("namespaces", namespaces)
                    .put("sessionId", current.sessionId)
                    .put("statusText", "Ready")
                    .put("transportId", current.transportId)
                    .put("launchingSenderId", current.launchingSenderId);
            applications.put(app);
        }

        JSONObject volume = new JSONObject()
                .put("level", 1.0)
                .put("muted", false)
                .put("controlType", "attenuation")
                .put("stepInterval", 0.05);
        status.put("applications", applications)
                .put("isActiveInput", true)
                .put("isStandBy", false)
                .put("volume", volume);
        JSONObject response = new JSONObject()
                .put("responseType", "RECEIVER_STATUS")
                .put("type", "RECEIVER_STATUS")
                .put("requestId", requestId)
                .put("status", status);
        return text(sender, RECEIVER, response.toString());
    }

    private JSONObject deviceInfo(int requestId) throws JSONException {
        return new JSONObject()
                .put("type", "DEVICE_INFO")
                .put("requestId", requestId)
                .put("deviceInfo", new JSONObject()
                        .put("manufacturer", "TestCast Project")
                        .put("modelName", "Android TV")
                        .put("productName", "TestCast")
                        .put("version", "0.9.0")
                        .put("buildVersion", "0.9.0")
                        .put("capabilities", new JSONArray().put("video_out").put("audio_out"))
                        .put("connectionType", "wifi")
                        .put("ssdpUdn", "uuid:" + deviceId));
    }

    /**
     * The original receiver does not impose a small hard-coded app allowlist:
     * it loads a large application registry and has a fallback for unknown IDs.
     * Mirror that fallback here so senders can launch arbitrary Cast app IDs.
     * Actual playback still depends on the namespace/protocol that app uses.
     */
    static boolean isSupportedApp(String appId) {
        if (appId == null) return false;
        String normalized = appId.trim();
        return normalized.matches("[A-Za-z0-9._-]{1,128}")
                && !"receiver-0".equalsIgnoreCase(normalized)
                && !"sender-0".equalsIgnoreCase(normalized)
                // YouTube is advertised and launched by our DIAL endpoint, not Cast V2.
                && !isYouTubeAppId(normalized);
    }

    private static boolean isYouTubeAppId(String appId) {
        if (appId == null) return false;
        for (String id : YOUTUBE_APP_IDS) {
            if (id.equalsIgnoreCase(appId)) return true;
        }
        return false;
    }

    private static String displayNameFor(String appId) {
        if (DEFAULT_MEDIA_RECEIVER.equalsIgnoreCase(appId)) return "Default Media Receiver";
        if (isYouTubeAppId(appId)) return "YouTube";
        if ("0F5096E8".equalsIgnoreCase(appId)) return "Chrome Mirroring";
        if ("674A0243".equalsIgnoreCase(appId)) return "Screen Mirroring";
        // Unknown IDs use the original receiver's generic CrKey fallback.
        return "CrKey";
    }

    private static String jsonKeys(JSONObject value) {
        JSONArray names = value == null ? null : value.names();
        if (names == null || names.length() == 0) return "[]";
        StringBuilder result = new StringBuilder("[");
        int count = Math.min(names.length(), 16);
        for (int i = 0; i < count; i++) {
            if (i > 0) result.append(",");
            result.append(names.optString(i));
        }
        if (names.length() > count) result.append(",…");
        return result.append("]").toString();
    }

    private static JSONObject parseJson(String value) {
        try { return new JSONObject(value); }
        catch (JSONException ignored) { return new JSONObject(); }
    }

    private String activeTransportId() {
        ApplicationSession current = application;
        return current == null ? RECEIVER_ID : current.transportId;
    }

    private String responseSourceId(CastV2Message incoming) {
        ApplicationSession current = application;
        if (current != null && (current.transportId.equals(incoming.destinationId)
                || current.sessionId.equals(incoming.destinationId))) {
            return incoming.destinationId;
        }
        return RECEIVER_ID;
    }

    private static String describeMediaUrl(String value) {
        if (value == null || value.isEmpty()) return "<empty>";
        try {
            java.net.URI uri = java.net.URI.create(value);
            String scheme = uri.getScheme() == null ? "unknown" : uri.getScheme();
            String host = uri.getHost() == null ? "local-or-file" : uri.getHost();
            return scheme + "://" + host + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
        } catch (RuntimeException invalid) {
            return "<non-url:" + value.length() + " chars>";
        }
    }

    private static CastV2Message text(String destination, String namespace, String payload) {
        return text(RECEIVER_ID, destination, namespace, payload);
    }

    private static CastV2Message text(String source, String destination, String namespace, String payload) {
        return CastV2Message.stringMessage(source, destination, namespace, payload);
    }
}