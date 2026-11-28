package com.touchque.sdk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** refreshEnrollment() deletes the keys only when Touchque says this device is gone, not for any 401/403. */
class EnrollmentEndTest {
    @Test
    fun aGoneDeviceEndsTheEnrollment() {
        assertTrue(Touchque.meansUnlinked(TouchqueException("not_mobile_device", "This device is not a mobile SDK device", 404)))
        assertTrue(Touchque.meansUnlinked(TouchqueException("DEVICE_NOT_REGISTERED", "Device not found.", 401)))
        assertTrue(Touchque.meansUnlinked(TouchqueException("DEVICE_SECRET_MISSING", "Device has no secret configured.", 401)))
        assertTrue(Touchque.meansUnlinked(TouchqueException("SIGNATURE_INVALID", "Device signature verification failed", 403)))
    }

    @Test
    fun aWrongClockAFirewallOrAFeatureRefusalDoesNot() {
        assertFalse(Touchque.meansUnlinked(TouchqueException("TIMESTAMP_EXPIRED", "Timestamp out of ±60s tolerance", 401)))
        assertFalse(Touchque.meansUnlinked(TouchqueException("NONCE_INVALID", "Nonce already used", 401)))
        assertFalse(Touchque.meansUnlinked(TouchqueException("ACCESS_DENIED", "Access denied by firewall", 403)))
        assertFalse(Touchque.meansUnlinked(TouchqueException("feature_not_in_plan", "Not in the plan.", 403, "mobile_sdk")))
        assertFalse(Touchque.meansUnlinked(TouchqueException("http_404", "Touchque answered 404", 404)))
        assertFalse(Touchque.meansUnlinked(TouchqueException("network", "No connection to Touchque")))
    }
}
