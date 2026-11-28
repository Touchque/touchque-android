package com.touchque.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A feature refusal is told apart by its code, so the enrollment is not dropped for it. */
class FeatureRefusalTest {
    @Test
    fun `each feature code maps to its refusal and other codes to none`() {
        assertEquals(TouchqueFeatureRefusal.NOT_IN_PLAN, TouchqueException("feature_not_in_plan", "Not in the plan.", 403, "mobile_sdk").featureRefusal)
        assertEquals(TouchqueFeatureRefusal.READ_ONLY, TouchqueException("feature_read_only", "Read-only.", 403).featureRefusal)
        assertEquals(TouchqueFeatureRefusal.OFF, TouchqueException("feature_off", "Off.", 403).featureRefusal)
        assertEquals("mobile_sdk", TouchqueException("feature_not_in_plan", "Not in the plan.", 403, "mobile_sdk").feature)
        assertNull(TouchqueException("forbidden", "No.", 403).featureRefusal)
    }
}
