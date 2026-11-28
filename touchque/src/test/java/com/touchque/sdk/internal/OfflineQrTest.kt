package com.touchque.sdk.internal

import com.touchque.sdk.Fixtures
import com.touchque.sdk.TouchqueException
import com.touchque.sdk.bridge.TouchqueBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Every way an offline QR or the offline key can fail has one stable code (the same on iOS). */
class OfflineQrTest {
    private val vectors = Fixtures.json("offline-sign-vectors.json")
    private val c = vectors.getJSONObject("challenge")
    private val secret = c.getString("deviceSecret")
    private val iid = c.getJSONObject("qrAccount").getString("iid")
    private val usr = c.getJSONObject("qrAccount").getString("usr")
    private val body = c.getJSONObject("expectedBody")

    private fun code(block: () -> Unit): String = assertThrows(TouchqueException::class.java) { block() }.code
    private fun open(qr: String, kid: String = "k1", user: String = usr) = OfflineCrypto.openChallenge(qr, kid, secret, iid, user)
    private fun body(change: JSONObject.() -> Unit) = JSONObject(body.toString()).apply(change).toString()

    /** A QR sealed as the server seals it: AES-256-GCM with the account's QR key, associated data "TQ2|<kid>". */
    private fun seal(plain: String, kid: String = "k1", key: ByteArray = OfflineCrypto.qrKey(secret, iid, usr)): String {
        val s = AesGcm.seal(key, plain.toByteArray(), "TQ2|$kid".toByteArray())
        return "TQ2.$kid." + B64.encodeUrl(s.iv + s.ciphertext + s.tag)
    }

    @Test
    fun theVectorsOpen() {
        val challenge = open(c.getString("qr"))
        assertEquals("Demo Bank", challenge.companyName)
        assertEquals(listOf("Amount", "Recipient"), challenge.details.map { it.label })
        assertEquals(1790000120_000L, challenge.expiresAtMs)
        assertEquals(listOf("47", "82", "15"), open(c.getJSONObject("numberMatch").getString("qr")).numberChoices)
        // The user name is compared without case, as the server writes it.
        assertEquals("0b8f3f0e-6f0c-4a55-9d59-2f2d3c1b7a11", open(seal(body.toString()), user = usr.uppercase()).id)
    }

    @Test
    fun offlineQrInvalid() {
        for (text in listOf("", "hello", "https://touchque.com", "TQ3:6BFOXN", "TQ2.k1", "TQ2..AAAAAAAA", "TQ2.k1.a.b", "TQ2.k1.***", "TQ2.k1.AAAA")) {
            assertEquals("'$text'", "offline_qr_invalid", code { open(text) })
        }
        // Sealed with this account's key, but not a body this SDK reads.
        assertEquals("offline_qr_invalid", code { open(seal("not json")) })
        assertEquals("another version", "offline_qr_invalid", code { open(seal(body { put("v", 3) })) })
        assertEquals("offline_qr_invalid", code { open(seal(body { remove("v") })) })
        assertEquals("a body for another key id", "offline_qr_invalid", code { open(seal(body { put("kid", "k9") })) })
        assertEquals("offline_qr_invalid", code { open(seal(body { remove("cid") })) })
        assertEquals("offline_qr_invalid", code { open(seal(body { put("exp", "soon") })) })
        assertEquals("offline_qr_invalid", code { open(seal(body { put("det", org.json.JSONArray().put(JSONObject().put("value", "no label"))) })) })
    }

    @Test
    fun offlineKeysRenewed() {
        // Made for server keys this phone does not hold now (renewed since, or not synced yet).
        assertEquals("offline_keys_renewed", code { open(c.getString("qr"), kid = "k2") })
        assertEquals("offline_keys_renewed", code { open(seal(body { put("kid", "k0") }, kid = "k0")) })
    }

    @Test
    fun notForThisPhone() {
        val other = c.getJSONObject("otherAccount")
        assertEquals("another account", "not_for_this_phone", code { OfflineCrypto.openChallenge(c.getString("qr"), "k1", secret, other.getString("iid"), other.getString("usr")) })
        assertEquals("another phone's device secret", "not_for_this_phone", code { OfflineCrypto.openChallenge(c.getString("qr"), "k1", "f".repeat(64), iid, usr) })
        assertEquals("altered", "not_for_this_phone", code { open(c.getString("tamperedQr")) })
        // Opened with this key, but naming someone else.
        assertEquals("not_for_this_phone", code { open(seal(body { put("usr", "someone.else@demobank.example") })) })
        assertEquals("not_for_this_phone", code { open(seal(body { put("iid", "99999999-2222-4333-8444-555555555555") })) })
    }

    @Test
    fun offlineNotReady() {
        val dk = vectors.getJSONObject("deviceKey")
        val good = JSONObject().put("kid", dk.getString("kid")).put("kem", dk.getString("serverKemPublicX963B64"))
        assertEquals(dk.getString("kid"), OfflineConfig.parse(good.toString()).kid)
        // Nothing stored yet (Android 11 or older, or not opened online since the enrollment), or nothing usable.
        for (stored in listOf(null, "", "not json", "{}", JSONObject(good.toString()).put("kid", "").toString(), JSONObject(good.toString()).put("kem", "AAAA").toString())) {
            assertEquals("$stored", "offline_not_ready", code { OfflineConfig.parse(stored) })
        }
    }

    @Test
    fun theWrappersGetTheSameCodes() {
        for (e in listOf(TouchqueException.offlineNotReady(), TouchqueException.notForThisPhone(), TouchqueException.offlineQrInvalid(), TouchqueException.offlineKeysRenewed())) {
            assertEquals(e.code, TouchqueBridge.bridgeError(e).code)
        }
        assertEquals(listOf("offline_not_ready", "not_for_this_phone", "offline_qr_invalid", "offline_keys_renewed"),
            listOf(TouchqueException.offlineNotReady(), TouchqueException.notForThisPhone(), TouchqueException.offlineQrInvalid(), TouchqueException.offlineKeysRenewed()).map { it.code })
    }
}
