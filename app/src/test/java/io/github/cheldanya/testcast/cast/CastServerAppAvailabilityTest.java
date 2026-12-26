package io.github.cheldanya.testcast.cast;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class CastServerAppAvailabilityTest {
    @Test
    public void unknownValidCastApplicationsUseGenericFallback() {
        assertTrue(CastServer.isSupportedApp("VK_TEST_APP"));
        assertTrue(CastServer.isSupportedApp("A1B2C3D4"));
        assertTrue(CastServer.isSupportedApp("com.example.receiver"));
    }

    @Test
    public void knownYouTubeApplicationsAreHandledByDialInsteadOfCast() {
        assertFalse(CastServer.isSupportedApp("YouTube"));
        assertFalse(CastServer.isSupportedApp("233637DE"));
        assertTrue(CastServer.isSupportedApp("07A4434E"));
        assertFalse(CastServer.isSupportedApp("CFE7FEDA"));
    }

    @Test
    public void webVideoCasterApplicationUsesGenericReceiverFallback() {
        assertTrue(CastServer.isSupportedApp("B79F1B0A"));
    }

    @Test
    public void malformedAndReservedTransportIdsAreNotApplications() {
        assertFalse(CastServer.isSupportedApp(""));
        assertFalse(CastServer.isSupportedApp("bad app id"));
        assertFalse(CastServer.isSupportedApp("receiver-0"));
        assertFalse(CastServer.isSupportedApp("sender-0"));
    }
}
