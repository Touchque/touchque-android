package com.touchque.sdk

import com.touchque.sdk.internal.OfflineCrypto
import com.touchque.sdk.internal.P256
import com.touchque.sdk.internal.TQCrypto
import com.touchque.sdk.internal.VishingShield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.spec.ECPrivateKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement

/**
 * The SDK's texts and codes are byte for byte the server's: checked against
 * the shared vectors in fixtures/ (also used by Touchque's server, apps and
 * server SDKs).
 */
class VectorsTest {
    private fun fixture(name: String): JSONObject = Fixtures.json(name)

    @Test
    fun vishingShieldContextAndMessages() {
        val v = fixture("vishing-shield-vectors.json")
        val cases = v.getJSONObject("ctx").getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val f = c.getJSONObject("fields")
            val ctx = VishingShield.Context(
                VishingShield.Call.values().first { it.wire == f.getString("call") },
                VishingShield.Flag.values().first { it.wire == f.getString("capture") },
                VishingShield.Flag.values().first { it.wire == f.getString("remote") },
            )
            assertEquals(c.getString("name"), c.getString("expected"), ctx.canonical)
            assertEquals(c.getString("name"), c.getBoolean("coaching"), ctx.isCoaching)
        }
        val messages = v.getJSONArray("messages")
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            val id = m.getString("requestId")
            val actual = when (m.getString("name")) {
                "ctx" -> VishingShield.ctxMessage(id, m.getString("ctx"))
                "reconfirm" -> VishingShield.reconfirmMessage(id, m.getString("ctx"))
                "revokeCoached" -> VishingShield.revokeMessage(id, "COACHED")
                "revokeUndo" -> VishingShield.revokeMessage(id, "UNDO")
                else -> continue
            }
            assertEquals(m.getString("expected"), actual)
        }
    }

    @Test
    fun callBucketFromLooks() {
        val callState = fixture("vishing-shield-vectors.json").getJSONObject("callState")
        assertEquals(VishingShield.RECENT_CALL_WINDOW_MS, callState.getLong("windowSeconds") * 1000)
        val cases = callState.getJSONArray("cases")
        assert(cases.length() > 0)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val looks = c.getJSONArray("looks")
            var memory = VishingShield.CallMemory()
            for (j in 0 until looks.length()) {
                val look = looks.getJSONObject(j)
                memory = memory.look(look.getBoolean("active"), look.getLong("at") * 1000).first
            }
            val last = looks.getJSONObject(looks.length() - 1)
            val expected = c.getJSONObject("expected")
            assertEquals(name, expected.getString("call"), memory.callState(last.getBoolean("active"), last.getLong("at") * 1000).wire)
            assertEquals(name, if (expected.isNull("endedAt")) null else expected.getLong("endedAt") * 1000, memory.lastEndedAt)
        }
        val (legacy, ended) = VishingShield.CallMemory(wasActive = true).look(false, 1_000_000L)
        assertNull(ended)
        assertEquals(VishingShield.Call.NONE, legacy.callState(false, 1_000_000L))
    }

    @Test
    fun offlineKeyCodesAndTotp() {
        val v = fixture("offline-sign-vectors.json")
        val dk = v.getJSONObject("deviceKey")
        val priv = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(dk.getString("devicePrivateRawHex"), 16), P256.params))
        val kem = P256.publicKeyFromX963(Base64.getDecoder().decode(dk.getString("serverKemPublicX963B64")))
        val shared = KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(kem, true); generateSecret() }
        val k = OfflineCrypto.deriveK(shared, dk.getString("deviceId"), dk.getString("kid"))
        assertEquals(dk.getString("expectedKHex"), k.joinToString("") { "%02x".format(it) })

        val codes = v.getJSONArray("code")
        for (i in 0 until codes.length()) {
            val c = codes.getJSONObject(i)
            val f = c.getJSONObject("fields")
            val details = f.optJSONArray("details")?.let { a -> (0 until a.length()).map { TouchqueRequest.Detail(a.getJSONObject(it).getString("label"), a.getJSONObject(it).getString("value")) } } ?: emptyList()
            val message = OfflineCrypto.codeMessage(f.getString("cid"), f.getString("iid"), f.getString("type"), f.getString("n"), f.getLong("exp"), details, f.optString("pick").ifEmpty { null })
            if (c.has("expectedMessage")) assertEquals(c.getString("name"), c.getString("expectedMessage"), message)
            assertEquals(c.getString("name"), c.getString("expectedCode"), OfflineCrypto.code(k, message))
        }
        for (name in listOf("totp", "totpUnanchored")) {
            val t = v.getJSONObject(name)
            val f = t.getJSONObject("fields")
            val message = OfflineCrypto.totpMessage(f.getString("iid"), f.getString("usr"), f.getLong("step"), f.optBoolean("anchored", true))
            assertEquals(t.getString("expectedMessage"), message)
            assertEquals(t.getString("expectedCode"), OfflineCrypto.code(k, message))
        }
    }

    @Test
    fun offlineQrOpensForItsAccount() {
        val c = fixture("offline-sign-vectors.json").getJSONObject("challenge")
        val account = c.getJSONObject("qrAccount")
        assertEquals(c.getString("expectedQrKeyHex"), OfflineCrypto.qrKey(c.getString("deviceSecret"), account.getString("iid"), account.getString("usr")).joinToString("") { "%02x".format(it) })
        val challenge = OfflineCrypto.openChallenge(c.getString("qr"), "k1", c.getString("deviceSecret"), account.getString("iid"), account.getString("usr"))
        assertEquals("0b8f3f0e-6f0c-4a55-9d59-2f2d3c1b7a11", challenge.id)
        assertEquals("WITHDRAW", challenge.type)
        assertNotNull(challenge.details)
        // Other accounts and an altered QR: OfflineQrTest.
    }

    @Test
    fun secondThoughtAnswers() {
        val payload = JSONObject()
            .put("requestId", "r1").put("externalUsername", "ada").put("integrationId", "i1")
            .put("secondThought", JSONObject().put("questions", org.json.JSONArray()
                .put(JSONObject().put("id", "someone_guiding").put("text", "Is someone telling you to do this?"))
                .put(JSONObject().put("id", "know_recipient").put("text", "Do you know the recipient?"))))
        val request = com.touchque.sdk.internal.RequestParsing.parse(payload)!!
        assertEquals(listOf("someone_guiding", "know_recipient"), request.questions.map { it.id })
        assertNull(TQCrypto.answersString(request.questions, mapOf("someone_guiding" to false)))
        val answers = TQCrypto.answersString(request.questions, mapOf("know_recipient" to true, "someone_guiding" to false))!!
        assertEquals("someone_guiding=no;know_recipient=yes", answers)
        assertEquals("touchque-answers:v1\nr1\nsomeone_guiding=no;know_recipient=yes", TQCrypto.answersMessage("r1", answers))
        assertEquals("answers", TouchqueReconfirmation("r1", "t", "c", 0, "answers").situation)
    }

    @Test
    fun approvalMessageAndEnrollChallenge() {
        val details = listOf(TouchqueRequest.Detail("New delivery address", "12 Harbour Road, Springfield"))
        val digest = TQCrypto.sha256Hex("New delivery address\u001F12 Harbour Road, Springfield")
        assertEquals("touchque-approve:v2\nr1\nCHANGE_ADDRESS\n42\n$digest", TQCrypto.approvalMessage("r1", "CHANGE_ADDRESS", "42", details))
        assertEquals("touchque-approve:v2\nr1\nLOGIN\n\n", TQCrypto.approvalMessage("r1", "LOGIN", null, emptyList()))
        // The same bytes the server computes for the enrollment's attestation challenge.
        val token = "tqe_" + "A".repeat(43)
        val expected = java.security.MessageDigest.getInstance("SHA-256").digest("touchque-mobile-enroll:v1\n${TQCrypto.sha256Hex(token)}".toByteArray())
        assertEquals(expected.toList(), TQCrypto.androidEnrollChallenge(token).toList())
    }
}
