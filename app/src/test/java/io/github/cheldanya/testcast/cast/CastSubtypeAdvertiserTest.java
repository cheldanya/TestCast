package io.github.cheldanya.testcast.cast;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class CastSubtypeAdvertiserTest {
    @Test
    public void acceptsAnyWellFormedGoogleCastSubtypeBrowse() {
        assertTrue(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "_%9e5e7c8f47989526c9bcd95d24084f6f0b27c5ed._sub._googlecast._tcp.local"));
        assertTrue(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "_0f5096e8._sub._googlecast._tcp.local"));
        assertTrue(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "_hdk._sub._googlecast._tcp.local"));
        assertTrue(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "_eureka._sub._googlecast._tcp.local"));
        assertTrue(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "_new-vendor_subtype-7._sub._googlecast._tcp.local"));
    }

    @Test
    public void rejectsOtherDnsSdServicesAndMalformedSubtypes() {
        assertFalse(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "_airplay._sub._airplay._tcp.local"));
        assertFalse(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "_googlecast._tcp.local"));
        assertFalse(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "._sub._googlecast._tcp.local"));
        assertFalse(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(
                "_bad.label._sub._googlecast._tcp.local"));
        assertFalse(CastSubtypeAdvertiser.isGoogleCastSubtypeQuery(null));
    }
}
