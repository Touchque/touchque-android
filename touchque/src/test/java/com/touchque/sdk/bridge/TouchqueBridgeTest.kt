package com.touchque.sdk.bridge

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.touchque.sdk.TouchqueException
import com.touchque.sdk.TouchqueOutcome
import com.touchque.sdk.TouchqueRejectReason
import com.touchque.sdk.TouchqueRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** What React Native and Flutter receive: plain values, milliseconds, null for absent fields, stable codes. */
class TouchqueBridgeTest {
    private val request = TouchqueRequest(
        id = "r1", type = "CHANGE_ADDRESS", title = "Change delivery address", summary = "", critical = true,
        externalUsername = "ada", integrationId = "i1", companyName = "Demo Shop", brandColor = "#0A7AFF", referenceId = null,
        createdAtMs = 1_793_008_800_000, expiresAtMs = 1_793_008_830_000,
        details = listOf(TouchqueRequest.Detail("New delivery address", "12 Harbour Road, Springfield")),
        origin = TouchqueRequest.Origin(null, null, "Chrome", "Windows", "desktop"),
        numberDigits = 2, risk = null, mirror = TouchqueRequest.Mirror("proxy", "xn--shp-hdd.example"), codeReply = null, callAware = true,
        questions = listOf(TouchqueRequest.Question("someone_guiding", "Is someone telling you to do this?")),
    )

    @Test
    fun requestIsPlainValues() {
        val d = TouchqueBridge.encode(request)
        assertEquals("r1", d["id"])
        assertEquals(1_793_008_830_000L, d["expiresAt"])
        assertEquals(2, d["numberDigits"])
        assertNull(d["referenceId"])
        assertNull(d["risk"])
        assertEquals(true, (d["mirror"] as Map<*, *>)["isPhishing"])
        assertEquals("Chrome · Windows", (d["origin"] as Map<*, *>)["summary"])
        assertEquals("12 Harbour Road, Springfield", ((d["details"] as List<*>)[0] as Map<*, *>)["value"])
        assertEquals("someone_guiding", ((d["questions"] as List<*>)[0] as Map<*, *>)["id"])
    }

    @Test
    fun outcomesAndReasons() {
        assertEquals(mapOf("status" to "approved", "provisional" to true), TouchqueBridge.encode(TouchqueOutcome.Approved(true)))
        assertEquals(mapOf("status" to "rejected"), TouchqueBridge.encode(TouchqueOutcome.Rejected))
        assertEquals(null, TouchqueBridge.encode(TouchqueOutcome.Refused(null, "No"))["code"])
        // Every refusal says whether the request stays open.
        assertEquals(mapOf("status" to "refused", "code" to "TIMEOUT", "message" to "Try again.", "retryable" to true), TouchqueBridge.encode(TouchqueOutcome.Refused("TIMEOUT", "Try again.")))
        assertEquals(false, TouchqueBridge.encode(TouchqueOutcome.Refused("CHALLENGE_MISMATCH", "No"))["retryable"])
        assertEquals(TouchqueRejectReason.COACHED, TouchqueBridge.rejectReason("coached"))
        assertEquals(TouchqueRejectReason.DECLINE, TouchqueBridge.rejectReason(null))
        assertEquals("invalid_argument", assertThrows(TouchqueBridgeException::class.java) { TouchqueBridge.rejectReason("maybe") }.code)
        assertEquals("Approve: Change delivery address at Demo Shop", TouchqueBridge.fill("Approve: {title} at {company}", request))
    }

    @Test
    fun pushDataBecomesFcmStrings() {
        val data = TouchqueBridge.pushData(mapOf("touchque" to mapOf("v" to 1, "did" to "d1"), "other" to "x", "gone" to null))
        assertEquals("x", data["other"])
        assertEquals(1, org.json.JSONObject(data["touchque"]!!).getInt("v"))
        assertNull(data["gone"])
    }

    @Test
    fun themeFromPlainValues() {
        val theme = TouchqueBridge.theme(null, mapOf(
            "accent" to "#FF6600", "danger" to "#11223380", "cornerRadius" to 20, "displayName" to "Demo Shop",
            "strings" to mapOf(
                // An iOS-style %@ placeholder and non-ASCII text pass through; iOS-only keys are ignored.
                "approve" to "Confirm", "asking" to "%@ asks you to confirm this café order", "screenSharedTitle" to "iOS only",
                "riskReasons" to mapOf("new_country" to "First sign-in from this country"),
            ),
        ))
        assertEquals(Color(0xFFFF6600), theme.accent)
        assertEquals(Color(red = 0x11, green = 0x22, blue = 0x33, alpha = 0x80), theme.danger)
        assertEquals(20.dp, theme.cornerRadius)
        assertEquals("Demo Shop", theme.displayName)
        assertEquals("Confirm", theme.strings.approve)
        assertEquals("%s asks you to confirm this café order", theme.strings.asking)
        assertEquals("First sign-in from this country", theme.strings.riskReasons["new_country"])
        assertNotNull("a map is merged, not replaced", theme.strings.riskReasons["anonymizer_tor"])
        assertNull(TouchqueBridge.color("#12345"))
    }

    @Test
    fun failuresKeepTheirStableCodes() {
        for (code in listOf(
            "insecure_base_url", "tls_pin_mismatch", "network", "offline_not_ready", "not_for_this_phone", "offline_qr_invalid",
            "offline_keys_renewed", "authentication_cancelled", "not_enrolled", "feature_off", "already_enrolled",
        )) {
            val e = TouchqueBridge.bridgeError(TouchqueException(code, "Message for $code"))
            assertEquals(code, e.code)
            assertEquals("Message for $code", e.message)
        }
        assertEquals("not_configured", TouchqueBridge.bridgeError(IllegalStateException("Touchque is not configured.")).code)
        val own = TouchqueBridgeException("request_not_found", "Gone.")
        assertSame(own, TouchqueBridge.bridgeError(own))
    }

    @Test
    fun theRetryTextCanBeTranslated() {
        val theme = TouchqueBridge.theme(null, mapOf("strings" to mapOf("tryAgain" to "Erneut versuchen", "refused" to mapOf("TIMEOUT" to "Keine Antwort."))))
        assertEquals("Erneut versuchen", theme.strings.tryAgain)
        assertEquals("Keine Antwort.", theme.strings.refused["TIMEOUT"])
        assertNotNull("a map is merged, not replaced", theme.strings.refused["RISK_ENGINE_UNAVAILABLE"])
    }

    @Test
    fun attributionCanBeTranslatedButNotRemoved() {
        val translated = TouchqueBridge.theme(null, mapOf("strings" to mapOf("securedBy" to "Café checkout · protected by Touchque")))
        assertEquals("Café checkout · protected by Touchque", translated.strings.attribution)
        val removed = TouchqueBridge.theme(null, mapOf("strings" to mapOf("securedBy" to "Secured by Acme")))
        assertEquals("a text without Touchque falls back to the default", "Secured by Touchque", removed.strings.attribution)
        assertEquals("Secured by Touchque", com.touchque.sdk.ui.TouchqueStrings(securedBy = "").attribution)
    }
}
