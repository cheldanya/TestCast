package io.github.cheldanya.testcast.cast;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public final class CastV2MessageTest {
    @Test
    public void stringMessageRoundTripsAllEnvelopeFields() throws Exception {
        CastV2Message original = CastV2Message.stringMessage(
                "sender-0", "receiver-0",
                "urn:x-cast:com.google.cast.tp.heartbeat",
                "{\"type\":\"PING\"}");

        CastV2Message decoded = CastV2Message.decode(original.encode());

        assertEquals(0, decoded.protocolVersion);
        assertEquals("sender-0", decoded.sourceId);
        assertEquals("receiver-0", decoded.destinationId);
        assertEquals("urn:x-cast:com.google.cast.tp.heartbeat", decoded.namespace);
        assertEquals(CastV2Message.PAYLOAD_STRING, decoded.payloadType);
        assertEquals("{\"type\":\"PING\"}", decoded.payloadUtf8);
    }

    @Test
    public void binaryMessagePreservesPayloadBytes() throws Exception {
        byte[] challenge = new byte[]{0, 1, 2, 0x7f, (byte) 0xff};
        CastV2Message original = CastV2Message.binaryMessage(
                "sender-0", "receiver-0",
                "urn:x-cast:com.google.cast.tp.deviceauth", challenge);

        CastV2Message decoded = CastV2Message.decode(original.encode());

        assertEquals(CastV2Message.PAYLOAD_BINARY, decoded.payloadType);
        assertArrayEquals(challenge, decoded.payloadBinary);
    }

    @Test
    public void binaryMessagePreservesEmptyPayloadField() throws Exception {
        CastV2Message original = CastV2Message.binaryMessage(
                "sender-0", "receiver-0",
                "urn:x-cast:com.google.cast.tp.deviceauth", new byte[0]);

        CastV2Message decoded = CastV2Message.decode(original.encode());

        assertEquals(CastV2Message.PAYLOAD_BINARY, decoded.payloadType);
        assertArrayEquals(new byte[0], decoded.payloadBinary);
    }

    @Test
    public void frameUsesBigEndianLengthPrefix() throws Exception {
        CastV2Message message = CastV2Message.stringMessage(
                "sender-0", "receiver-0", "namespace", "payload");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);

        CastV2Message.writeFrame(output, message);

        DataInputStream input = new DataInputStream(
                new ByteArrayInputStream(bytes.toByteArray()));
        byte[] frame = CastV2Message.readFrame(input);
        assertNotNull(frame);
        assertEquals(0, input.available());

        CastV2Message decoded = CastV2Message.decode(frame);
        assertEquals("payload", decoded.payloadUtf8);
    }

    @Test
    public void frameReaderReturnsNullOnCleanEof() throws Exception {
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(new byte[0]));
        assertNull(CastV2Message.readFrame(input));
    }

    @Test(expected = java.io.IOException.class)
    public void rejectsOversizedFrame() throws Exception {
        byte[] header = new byte[]{0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff};
        CastV2Message.readFrame(new DataInputStream(new ByteArrayInputStream(header)));
    }

    @Test
    public void utf8PayloadIsNotCorrupted() throws Exception {
        String payload = "{\"type\":\"PING\",\"label\":\"Тест\"}";
        CastV2Message decoded = CastV2Message.decode(CastV2Message.stringMessage(
                "sender-0", "receiver-0", "namespace", payload).encode());
        assertEquals(payload, decoded.payloadUtf8);
        assertTrue(new String(decoded.payloadUtf8.getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8).contains("Тест"));
    }
}
