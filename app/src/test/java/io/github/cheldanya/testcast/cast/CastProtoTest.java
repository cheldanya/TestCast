package io.github.cheldanya.testcast.cast;

import org.junit.Test;

import static org.junit.Assert.*;

public final class CastProtoTest {
    @Test
    public void decodesAuthChallengeUsingCastSchemaFieldNumbers() throws Exception {
        byte[] nonce = new byte[]{1, 2, 3, 4};
        CastProto.Message challenge = CastProto.message();
        challenge.addNumber(1, 2); // RSASSA-PSS
        challenge.addBytes(2, nonce); // sender_nonce
        challenge.addNumber(3, 1); // SHA-256
        CastProto.Message decoded = CastProto.parse(CastProto.encode(challenge));

        assertEquals(2L, decoded.number(1, -1));
        assertArrayEquals(nonce, decoded.bytes(2));
        assertEquals(1L, decoded.number(3, -1));
    }

    @Test
    public void encodesAuthResponseUsingCorrectHashNonceAndSignatureFields() throws Exception {
        byte[] signature = new byte[]{9, 8, 7};
        byte[] certificate = new byte[]{6, 5, 4};
        byte[] nonce = new byte[]{3, 2, 1};

        CastProto.Message response = CastProto.message();
        response.addBytes(1, signature);
        response.addBytes(2, certificate);
        response.addNumber(4, 2); // signature_algorithm: RSASSA-PSS
        response.addBytes(5, nonce); // sender_nonce
        response.addNumber(6, 1); // hash_algorithm: SHA-256

        CastProto.Message decoded = CastProto.parse(CastProto.encode(response));
        assertArrayEquals(signature, decoded.bytes(1));
        assertArrayEquals(certificate, decoded.bytes(2));
        assertEquals(2L, decoded.number(4, -1));
        assertArrayEquals(nonce, decoded.bytes(5));
        assertEquals(1L, decoded.number(6, -1));
    }

    @Test
    public void wrapsAuthResponseInDeviceAuthMessageFieldTwo() throws Exception {
        CastProto.Message response = CastProto.message();
        response.addBytes(1, new byte[]{1, 2, 3});
        CastProto.Message envelope = CastProto.message();
        envelope.addBytes(2, CastProto.encode(response));

        CastProto.Message decodedEnvelope = CastProto.parse(CastProto.encode(envelope));
        assertArrayEquals(CastProto.encode(response), decodedEnvelope.bytes(2));
    }

    @Test
    public void decodesCurrentEmptyDeviceAuthChallenge() throws Exception {
        CastProto.Message envelope = CastProto.message();
        envelope.addBytes(1, new byte[0]); // AuthChallenge is an empty message in CAST V2.1.0.

        CastProto.Message decoded = CastProto.parse(CastProto.encode(envelope));
        assertArrayEquals(new byte[0], decoded.bytes(1));
    }

    @Test
    public void acceptsEmptyDeviceAuthPayloadAsDefaultChallenge() throws Exception {
        // Empty challenge means PKCS#1 v1.5 + SHA-1 defaults and no sender nonce.
        CastProto.Message challenge = CastProto.message();
        assertEquals(1L, challenge.number(1, 1));
        assertEquals(0L, challenge.number(3, 0));
        assertArrayEquals(new byte[0], challenge.bytes(2));
    }
}
