package com.touchque.sdk

import com.touchque.sdk.bridge.TouchqueBridge
import com.touchque.sdk.ui.TouchqueStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The core, the drop-in screen and the bridge agree on which refusals leave the request to be answered again. */
class OutcomeTest {
    /** The same set as iOS's TouchqueOutcome.retryableCodes. */
    private val retryable = listOf(
        "APPROVAL_TOKEN_REQUIRED", "APPROVE_FAILED", "BIOMETRIC_ATTESTATION_EXPIRED", "BIOMETRIC_ATTESTATION_REQUIRED",
        "CHALLENGE_REQUIRED", "DEVICE_SECRET_UNAVAILABLE", "HARDWARE_SIGNATURE_REQUIRED", "NOT_AUTHENTICATED",
        "NOT_CONNECTED", "RISK_ENGINE_UNAVAILABLE", "TIMEOUT",
    )

    @Test
    fun theRetryableSetIsExactlyTheSharedOne() {
        assertEquals(retryable, RETRYABLE_CODES.toList())
        retryable.forEach { assertTrue(it, TouchqueOutcome.Refused(it, "Try again.").isRetryable) }
    }

    @Test
    fun aRefusalTheServerMarksNotTerminalKeepsTheRequestWhateverItsCode() {
        assertTrue(TouchqueOutcome.Refused("SAFE_APPROVAL_REQUIRED", "Please update the app.", terminal = false).isRetryable)
        assertTrue(TouchqueOutcome.Refused("A_FUTURE_CODE", "Try again.", terminal = false).isRetryable)
        assertTrue(TouchqueOutcome.Refused(null, "Try again.", terminal = false).isRetryable)
        assertTrue(TouchqueOutcome.Refused("RISK_ENGINE_UNAVAILABLE", "Try again.", terminal = false).isRetryable)
    }

    @Test
    fun finalOutcomesAreNotRetryable() {
        listOf("REQUEST_EXPIRED", "CHALLENGE_MISMATCH", "REQUEST_ALREADY_HANDLED", "VISHING_SUSPECTED", "E2E_DECRYPT_FAILED", "SUPERSEDED", null).forEach {
            assertFalse("$it", TouchqueOutcome.Refused(it, "No.").isRetryable)
            assertFalse("$it", TouchqueOutcome.Refused(it, "No.", terminal = true).isRetryable)
        }
        assertFalse(TouchqueOutcome.Approved(provisional = true).isRetryable)
        assertFalse(TouchqueOutcome.Rejected.isRetryable)
    }

    @Test
    fun theBridgeSaysWhetherARefusalIsRetryable() {
        assertEquals(
            mapOf("status" to "refused", "code" to "RISK_ENGINE_UNAVAILABLE", "message" to "Try again.", "retryable" to true),
            TouchqueBridge.encode(TouchqueOutcome.Refused("RISK_ENGINE_UNAVAILABLE", "Try again.")),
        )
        assertEquals(true, TouchqueBridge.encode(TouchqueOutcome.Refused("A_FUTURE_CODE", "Try again.", terminal = false))["retryable"])
        assertEquals(false, TouchqueBridge.encode(TouchqueOutcome.Refused("CHALLENGE_MISMATCH", "No.", terminal = true))["retryable"])
        assertEquals(false, TouchqueBridge.encode(TouchqueOutcome.Refused(null, "No."))["retryable"])
    }

    @Test
    fun theScreenShowsAFriendlyLineForEveryRetryableCode() {
        val s = TouchqueStrings()
        retryable.forEach { code ->
            val line = s.refused[code]
            assertNotNull(code, line)
            assertEquals(code, line, s.retryLine(code))
        }
        // A newer server's retryable code: the generic line, never the developer text.
        assertEquals(s.refused["APPROVE_FAILED"], s.retryLine("A_FUTURE_CODE"))
        assertEquals(s.refused["APPROVE_FAILED"], s.retryLine(null))
        // A translation that left the generic line out still shows a line.
        assertEquals(TouchqueStrings().refused["APPROVE_FAILED"], TouchqueStrings(refused = mapOf("TIMEOUT" to "Keine Antwort.")).retryLine("A_FUTURE_CODE"))
        assertEquals("Try again", s.tryAgain)
    }
}
