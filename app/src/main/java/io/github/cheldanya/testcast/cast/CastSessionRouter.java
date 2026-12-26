package io.github.cheldanya.testcast.cast;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Routes media messages between the session controller and connected senders. */
public final class CastSessionRouter {
    public static final String MEDIA_NAMESPACE = CastMediaController.MEDIA_NAMESPACE;
    public static final String SYSTEM_NAMESPACE = "urn:x-cast:com.google.cast.system";

    private final CastMediaController controller;
    private final Runnable sessionClosedListener;
    private final Set<String> senders = new LinkedHashSet<>();

    public CastSessionRouter(CastMediaController controller) {
        this(controller, null);
    }

    public CastSessionRouter(CastMediaController controller, Runnable sessionClosedListener) {
        this.controller = controller;
        this.sessionClosedListener = sessionClosedListener;
    }

    private void notifySessionClosed() {
        if (sessionClosedListener == null) return;
        try {
            sessionClosedListener.run();
        } catch (RuntimeException ignored) {
            // The UI can disappear while a network callback is closing the session.
        }
    }

    /**
     * Receives the decoded JSON envelope carried by a Cast V2 message.
     * The caller remains responsible for TLS, protobuf framing and transport lifetime.
     */
    public synchronized List<String> onEnvelope(String envelopeJson) {
        List<String> output = new ArrayList<>();
        try {
            JSONObject envelope = new JSONObject(envelopeJson);
            String namespace = envelope.optString("namespace", "");
            String senderId = envelope.optString("senderId", "");
            String data = envelope.optString("data", "");

            if (SYSTEM_NAMESPACE.equals(namespace)) {
                updateSenderSet(data);
                return output;
            }
            if (!MEDIA_NAMESPACE.equals(namespace)) return output;
            // Senders may poll after the TV-side playback surface has been closed.
            // GET_STATUS must still receive an empty IDLE media status in that case.
            if (!controller.isActive() && !isLoadRequest(data) && !isStatusRequest(data)) return output;
            if (!senderId.isEmpty()) senders.add(senderId);
            boolean wasActive = controller.isActive();

            for (CastMediaController.Outbound response : controller.handle(senderId, data)) {
                output.addAll(wrap(response));
            }
            if (wasActive && !controller.isActive()) notifySessionClosed();
        } catch (JSONException ignored) {
            // Invalid envelopes are ignored; transport diagnostics are logged by the caller.
        }
        return output;
    }

    public synchronized List<String> onPlaybackChanged(io.github.cheldanya.testcast.playback.PlaybackEngine.State state,
                                                         String errorMessage) {
        List<String> output = new ArrayList<>();
        boolean wasActive = controller.isActive();
        for (CastMediaController.Outbound response : controller.onPlaybackStateChanged(state, errorMessage)) {
            output.addAll(wrap(response));
        }
        if (wasActive && !controller.isActive()) notifySessionClosed();
        return output;
    }

    public synchronized List<String> tick() {
        List<String> output = new ArrayList<>();
        boolean wasActive = controller.isActive();
        for (CastMediaController.Outbound response : controller.tick()) output.addAll(wrap(response));
        if (wasActive && !controller.isActive()) notifySessionClosed();
        return output;
    }

    public synchronized List<String> closeSession() {
        List<String> output = new ArrayList<>();
        // Build and route the final IDLE status before clearing the sender list.
        for (CastMediaController.Outbound response : controller.onSessionClosed()) {
            output.addAll(wrap(response));
        }
        senders.clear();
        // Close the TV surface even if the media state already went idle but the
        // Activity is still visible (for example after a sender-side STOP/CLOSE).
        notifySessionClosed();
        return output;
    }

    /** True when a media LOAD is currently active, independent of sender ID. */
    public synchronized boolean isSessionActive() {
        return controller.isActive();
    }

    /** Identifies whether this sender owns the currently playing Cast media. */
    public synchronized boolean isActiveSessionSender(String senderId) {
        return controller.isActiveSessionSender(senderId);
    }

    private List<String> wrap(CastMediaController.Outbound response) {
        List<String> frames = new ArrayList<>();
        if (response.recipient != null) {
            frames.add(envelope(response.recipient, response.payload));
        } else {
            for (String sender : senders) {
                if (response.excludeRecipient == null || !response.excludeRecipient.equals(sender)) {
                    frames.add(envelope(sender, response.payload));
                }
            }
        }
        return frames;
    }

    private void updateSenderSet(String data) {
        try {
            JSONObject systemMessage = new JSONObject(data);
            String senderId = systemMessage.optString("senderId", "");
            String type = systemMessage.optString("type", "");
            if (senderId.isEmpty()) return;
            if ("senderconnected".equalsIgnoreCase(type)) {
                senders.add(senderId);
            } else if ("senderdisconnected".equalsIgnoreCase(type)) {
                senders.remove(senderId);
                if (controller.onSenderDisconnected(senderId)) notifySessionClosed();
            }
        } catch (JSONException ignored) { }
    }

    private static boolean isLoadRequest(String data) {
        try {
            JSONObject message = new JSONObject(data);
            JSONObject media = message.optJSONObject("media");
            if (!"LOAD".equals(message.optString("type", "")) || media == null) return false;
            return !media.optString("contentId", "").trim().isEmpty()
                    || !media.optString("contentUrl", "").trim().isEmpty()
                    || !media.optString("entity", "").trim().isEmpty();
        } catch (JSONException ignored) { return false; }
    }

    private static boolean isStatusRequest(String data) {
        try {
            return "GET_STATUS".equals(new JSONObject(data).optString("type", ""));
        } catch (JSONException ignored) {
            return false;
        }
    }

    private static String envelope(String senderId, String payload) {
        try {
            return new JSONObject().put("namespace", MEDIA_NAMESPACE)
                    .put("senderId", senderId).put("data", payload).toString();
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
}
