package com.touchque.sdk.internal

import com.google.crypto.tink.subtle.X25519
import com.touchque.sdk.TouchqueException
import com.touchque.sdk.TouchqueOfflineChallenge
import com.touchque.sdk.TouchqueRequest
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * The signatures, the end-to-end socket encryption and the offline codes the
 * Touchque server expects, byte for byte the same as the Touchque apps and the
 * server. No Android API in this file: the JVM unit tests check it against the
 * shared vectors in fixtures/.
 */

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal object B64 {
    fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun decode(s: String): ByteArray? = runCatching { Base64.getDecoder().decode(s) }.getOrNull()
    fun decodeUrl(s: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull()
    fun encodeUrl(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

internal object TQCrypto {
    fun nonce(): String = UUID.randomUUID().toString().replace("-", "").lowercase()
    fun timestamp(): Long = System.currentTimeMillis()

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).toHex()

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(message) }

    fun hmacHex(message: String, secret: String): String =
        hmacSha256(secret.toByteArray(Charsets.UTF_8), message.toByteArray(Charsets.UTF_8)).toHex()

    fun equal(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** HMAC(deviceSecret, "{deviceId}.{ts}.{nonce}.{sha256(body)}") headers. */
    fun signedHeaders(deviceId: String, deviceSecret: String, rawBody: String): Map<String, String> {
        val ts = timestamp()
        val n = nonce()
        return mapOf(
            "x-device-id" to deviceId,
            "x-device-signature" to hmacHex("$deviceId.$ts.$n.${sha256Hex(rawBody)}", deviceSecret),
            "x-timestamp" to ts.toString(),
            "x-nonce" to n,
        )
    }

    fun socketJoinSignature(deviceId: String, ts: Long, nonce: String, secret: String) = hmacHex("$deviceId.$ts.$nonce", secret)

    fun keyExchangeSignature(deviceId: String, ts: Long, publicKey: String, secret: String) =
        hmacHex("key_exchange.v2.$deviceId.$ts.$publicKey", secret)

    /** The server signs its ephemeral key over the whole handshake: a man in the middle can't substitute its own. */
    fun verifyKeyExchangeAck(deviceId: String, sessionId: String, clientPublic: String, serverPublic: String, signature: String, secret: String) =
        equal(hmacHex("key_exchange_ack.v2.$deviceId.$sessionId.$clientPublic.$serverPublic", secret), signature)

    /** Proof of an approval after authentication on a device without a hardware key. */
    fun biometricApprovalSignature(requestId: String, ts: Long, secret: String) = hmacHex("biometric_approve.$requestId.$ts", secret)

    fun detailsDigest(details: List<TouchqueRequest.Detail>): String {
        if (details.isEmpty()) return ""
        return sha256Hex(details.joinToString("\u001E") { "${it.label}\u001F${it.value}" })
    }

    /** "What you see is what you sign". */
    fun approvalMessage(requestId: String, type: String, challengeCode: String?, details: List<TouchqueRequest.Detail>) =
        listOf("touchque-approve:v2", requestId, type, challengeCode ?: "", detailsDigest(details)).joinToString("\n")

    /** Second Thought answers in the asked order: "id1=yes;id2=no"; null while one is missing. */
    fun answersString(questions: List<TouchqueRequest.Question>, answers: Map<String, Boolean>): String? {
        val parts = questions.map { q -> "${q.id}=${if (answers[q.id] ?: return null) "yes" else "no"}" }
        return parts.joinToString(";")
    }

    /** What the hardware key signs next to the approval: the Second Thought answers, as the server rebuilds them. */
    fun answersMessage(requestId: String, answers: String) = listOf("touchque-answers:v1", requestId, answers).joinToString("\n")

    fun postureMessage(requestId: String, posture: String) = listOf("touchque-posture:v1", requestId, posture).joinToString("\n")

    fun offlineKeyMessage(deviceId: String, challenge: String, publicKey: String) =
        listOf("touchque-offline-key:v1", deviceId, challenge, publicKey).joinToString("\n")

    /**
     * Android Key Attestation challenge at enrollment (the server computes the
     * same): SHA-256 of "touchque-mobile-enroll:v1\n{sha256(token)}".
     * The token's hash only, so the Keystore never sees the token; the
     * attestation certificate itself carries the key being enrolled.
     */
    fun androidEnrollChallenge(enrollmentToken: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest("touchque-mobile-enroll:v1\n${sha256Hex(enrollmentToken)}".toByteArray(Charsets.UTF_8))
}

/** RFC 5869 HKDF-SHA256. */
internal object Hkdf {
    fun sha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArrayOutputStream()
        var block = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()
            out.write(block)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }
}

/** AES-256-GCM, 12-byte IV, 16-byte tag. */
internal object AesGcm {
    const val IV_BYTES = 12
    const val TAG_BYTES = 16
    private val random = SecureRandom()

    class Sealed(val iv: ByteArray, val ciphertext: ByteArray, val tag: ByteArray)

    fun seal(key: ByteArray, plaintext: ByteArray, aad: ByteArray): Sealed {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val out = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, iv))
            updateAAD(aad)
            doFinal(plaintext)
        }
        return Sealed(iv, out.copyOfRange(0, out.size - TAG_BYTES), out.copyOfRange(out.size - TAG_BYTES, out.size))
    }

    fun open(key: ByteArray, iv: ByteArray, ciphertext: ByteArray, tag: ByteArray, aad: ByteArray): ByteArray? = runCatching {
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, iv))
            updateAAD(aad)
            doFinal(ciphertext + tag)
        }
    }.getOrNull()
}

/** The socket's end-to-end layer: X25519 (SPKI/DER base64) → HKDF → AES-256-GCM with the v2 AAD. */
internal object SocketE2E {
    private val SPKI_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00)

    class KeyPair(val privateKey: ByteArray, val publicKeySpki: String)

    fun generateKeyPair(): KeyPair {
        val priv = X25519.generatePrivateKey()
        return KeyPair(priv, B64.encode(SPKI_PREFIX + X25519.publicFromPrivate(priv)))
    }

    fun sessionKey(privateKey: ByteArray, serverSpki: String, sessionId: String): ByteArray? {
        val der = B64.decode(serverSpki) ?: return null
        if (der.size < 32) return null
        val shared = runCatching { X25519.computeSharedSecret(privateKey, der.copyOfRange(der.size - 32, der.size)) }.getOrNull() ?: return null
        return Hkdf.sha256(shared, "touchque-socket-e2e-v1".toByteArray(), "tq-socket-session-key:$sessionId".toByteArray(), 32)
    }

    fun aad(direction: String, event: String, sessionId: String, seq: Int): ByteArray =
        "tq-e2e-v2|$direction|$event|$sessionId|$seq".toByteArray(Charsets.UTF_8)
}

/** P-256 public keys as X9.63 (0x04 || X || Y). */
internal object P256 {
    val params: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun x963(publicKey: ECPublicKey): ByteArray = byteArrayOf(0x04) + publicKey.w.affineX.fixed32() + publicKey.w.affineY.fixed32()

    fun publicKeyFromX963(raw: ByteArray): ECPublicKey {
        require(raw.size == 65 && raw[0] == 0x04.toByte()) { "X9.63 uncompressed P-256 key expected" }
        val point = ECPoint(BigInteger(1, raw.copyOfRange(1, 33)), BigInteger(1, raw.copyOfRange(33, 65)))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
    }

    private fun BigInteger.fixed32(): ByteArray {
        val b = toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }
}

/** Vishing Shield: the phone's call / screen-share context and Second Thought messages. */
internal object VishingShield {
    const val RECENT_CALL_WINDOW_MS = 600_000L

    enum class Call(val wire: String) { ACTIVE("active"), RECENT("recent"), NONE("none"), NA("na") }
    enum class Flag(val wire: String) { ON("1"), OFF("0"), NA("na") }

    data class Context(val call: Call, val capture: Flag, val remote: Flag) {
        val canonical: String get() = "call=${call.wire};capture=${capture.wire};remote=${remote.wire}"
        val isCoaching: Boolean get() = call == Call.ACTIVE || call == Call.RECENT || capture == Flag.ON || remote == Flag.ON
    }

    /**
     * What the app remembers about calls. Same rule as the server's `callStateFromLooks` (shared
     * vectors, "callState"): an app that is not running does not see a call end, so when it next
     * looks and the call is gone, the end is dated to the last look that still saw the call, never
     * to the wake-up. Otherwise a call from hours ago reads as "recent" right after the app opens.
     * Times are Unix milliseconds.
     */
    data class CallMemory(
        val wasActive: Boolean = false,
        /** Last moment a connected call was seen */
        val lastSeenActiveAt: Long? = null,
        /** Stored end of the last call */
        val lastEndedAt: Long? = null,
    ) {
        /** One look: the new memory, and the end this look recorded (a call seen gone), if any. */
        fun look(active: Boolean, nowMs: Long): Pair<CallMemory, Long?> = when {
            active -> copy(wasActive = true, lastSeenActiveAt = nowMs) to null
            !wasActive -> this to null
            // A flag left by an older build has no time: when that call ended is unknown, so no end is recorded.
            lastSeenActiveAt == null -> copy(wasActive = false) to null
            else -> copy(wasActive = false, lastEndedAt = lastSeenActiveAt) to lastSeenActiveAt
        }

        /** The call bucket at [nowMs]; [quiet] is what "no call in the window" reads as (NONE, or NA where calls cannot be seen). */
        fun callState(active: Boolean, nowMs: Long, quiet: Call = Call.NONE): Call {
            if (active) return Call.ACTIVE
            val ended = lastEndedAt ?: return quiet
            return if (nowMs - ended in 0..RECENT_CALL_WINDOW_MS) Call.RECENT else quiet
        }
    }

    fun ctxMessage(requestId: String, ctx: String) = listOf("touchque-ctx:v1", requestId, ctx).joinToString("\n")
    fun reconfirmMessage(requestId: String, ctx: String) = listOf("touchque-reconfirm:v1", requestId, ctx).joinToString("\n")
    fun revokeMessage(requestId: String, reason: String) = listOf("touchque-revoke:v1", requestId, reason).joinToString("\n")

    /** Host only, lowercase, non-ASCII labels as punycode: a look-alike address can't pass for the brand. */
    fun displayHost(raw: String?): String? {
        var s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        s.indexOf("://").takeIf { it >= 0 }?.let { s = s.substring(it + 3) }
        s.indexOfFirst { it == '/' || it == '?' || it == '#' }.takeIf { it >= 0 }?.let { s = s.substring(0, it) }
        s.lastIndexOf('@').takeIf { it >= 0 }?.let { s = s.substring(it + 1) }
        s = s.lowercase()
        val host = s.split(".").joinToString(".") { label ->
            if (label.all { it.code < 0x80 }) label else runCatching { java.net.IDN.toASCII(label, java.net.IDN.ALLOW_UNASSIGNED) }.getOrDefault("")
        }.lowercase().filter { it in "abcdefghijklmnopqrstuvwxyz0123456789.-:[]" }.take(253)
        return host.ifEmpty { null }
    }
}

/** Offline codes, byte for byte as the server computes them. */
internal object OfflineCrypto {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    const val CODE_LENGTH = 7
    const val STEP_SECONDS = 30L

    fun deriveK(sharedSecret: ByteArray, deviceId: String, kid: String): ByteArray =
        Hkdf.sha256(sharedSecret, "touchque-offline-v1".toByteArray(), "$deviceId|$kid".toByteArray(), 32)

    fun totpMessage(iid: String, usr: String, step: Long, anchored: Boolean) =
        listOf(if (anchored) "touchque-offline-totp:v1" else "touchque-offline-totp:v1-unanchored", iid, usr.lowercase(), step.toString()).joinToString("\n")

    fun codeMessage(cid: String, iid: String, type: String, n: String, exp: Long, details: List<TouchqueRequest.Detail>, pick: String?) =
        buildList {
            addAll(listOf("touchque-offline:v1", cid, iid, type, n, exp.toString(), TQCrypto.detailsDigest(details)))
            if (!pick.isNullOrEmpty()) add("nm:$pick")
        }.joinToString("\n")

    fun code(key: ByteArray, message: String): String {
        val mac = TQCrypto.hmacSha256(key, message.toByteArray(Charsets.UTF_8))
        return buildString {
            for (i in 0 until CODE_LENGTH) {
                val bitOffset = i * 5
                val byteIndex = bitOffset shr 3
                val shift = 16 - (bitOffset and 7) - 5
                val window = ((mac[byteIndex].toInt() and 0xFF) shl 8) or (mac[byteIndex + 1].toInt() and 0xFF)
                append(ALPHABET[(window shr shift) and 31])
            }
        }
    }

    fun format(code: String) = if (code.length == CODE_LENGTH) "${code.take(3)}-${code.takeLast(4)}" else code

    /** The AES key of an account's offline QRs: HKDF over the device secret, the workspace and the user. */
    fun qrKey(deviceSecret: String, iid: String, usr: String): ByteArray =
        Hkdf.sha256(deviceSecret.toByteArray(Charsets.UTF_8), "touchque-offline-qr-v2".toByteArray(), "aes-256-gcm|$iid|${usr.lowercase()}".toByteArray(), 32)

    /**
     * Opens and reads a Touchque offline QR, "TQ2.<kid>.<base64url(iv || ciphertext || tag)>",
     * with this account's key. Each failure has one code: `offline_qr_invalid` (not a
     * Touchque offline QR, malformed, or another version), `offline_keys_renewed` (made
     * for server keys this phone does not hold now), `not_for_this_phone` (sealed for
     * another phone or account, or altered).
     */
    fun openChallenge(text: String, kid: String, deviceSecret: String, iid: String, usr: String): TouchqueOfflineChallenge {
        val parts = text.trim().split(".")
        if (parts.size != 3 || parts[0] != "TQ2" || parts[1].isEmpty()) throw TouchqueException.offlineQrInvalid()
        if (parts[1] != kid) throw TouchqueException.offlineKeysRenewed()
        val raw = B64.decodeUrl(parts[2]) ?: throw TouchqueException.offlineQrInvalid()
        if (raw.size < AesGcm.IV_BYTES + AesGcm.TAG_BYTES + 2) throw TouchqueException.offlineQrInvalid()
        val plain = AesGcm.open(
            qrKey(deviceSecret, iid, usr), raw.copyOfRange(0, AesGcm.IV_BYTES), raw.copyOfRange(AesGcm.IV_BYTES, raw.size - AesGcm.TAG_BYTES),
            raw.copyOfRange(raw.size - AesGcm.TAG_BYTES, raw.size), "TQ2|$kid".toByteArray(),
        ) ?: throw TouchqueException.notForThisPhone()
        val o = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull() ?: throw TouchqueException.offlineQrInvalid()
        if (o.optInt("v", -1) != 2 || o.optString("kid") != kid) throw TouchqueException.offlineQrInvalid()
        if (o.optString("iid") != iid || !o.optString("usr").equals(usr, ignoreCase = true)) throw TouchqueException.notForThisPhone()
        return try {
            val det = o.optJSONArray("det")?.let { a -> (0 until a.length()).map { TouchqueRequest.Detail(a.getJSONObject(it).getString("label"), a.getJSONObject(it).getString("value")) } } ?: emptyList()
            val ctx = o.optJSONObject("ctx") ?: JSONObject()
            TouchqueOfflineChallenge(
                id = o.getString("cid"), companyName = o.optString("aud"), externalUsername = o.optString("usr"), type = o.getString("type"),
                title = o.optString("tn"), critical = o.optBoolean("crit"), details = det,
                location = ctx.optString("loc").takeIf { it.isNotEmpty() }, device = ctx.optString("dev").takeIf { it.isNotEmpty() }, ip = ctx.optString("ip").takeIf { it.isNotEmpty() },
                expiresAtMs = o.getLong("exp") * 1000,
                numberChoices = o.optJSONArray("nm")?.let { a -> (0 until a.length()).map { a.getString(it) } },
                nonce = o.getString("n"), expSeconds = o.getLong("exp"),
            )
        } catch (e: JSONException) {
            throw TouchqueException.offlineQrInvalid()
        }
    }
}

/** The server's offline key as this phone registered it: its id and KEM public key. */
internal class OfflineConfig(val kid: String, val kem: ECPublicKey) {
    companion object {
        /** The stored config, or `offline_not_ready` when there is none yet or it can't be used. */
        fun parse(stored: String?): OfflineConfig {
            val o = stored?.let { runCatching { JSONObject(it) }.getOrNull() } ?: throw TouchqueException.offlineNotReady()
            val kid = o.optString("kid").takeIf { it.isNotEmpty() } ?: throw TouchqueException.offlineNotReady()
            val kem = B64.decode(o.optString("kem"))?.let { runCatching { P256.publicKeyFromX963(it) }.getOrNull() }
                ?: throw TouchqueException.offlineNotReady()
            return OfflineConfig(kid, kem)
        }
    }
}

/**
 * A code typed back (e.g. an SMS code) sealed to the requester's one-time
 * P-256 key: ECDH → HKDF-SHA256 (salt: request id, info "touchque-code-reply-v1")
 * → AES-256-GCM (AAD "touchque-code-reply:<id>"). Touchque only carries the ciphertext.
 */
internal object CodeReplyCrypto {
    fun clean(typed: String, spec: TouchqueRequest.CodeReply): String? {
        val code = typed.filter { it != ' ' && it != '-' }
        if (code.length < spec.minLength || code.length > spec.maxLength) return null
        if (!code.all { it.code < 0x80 && it.isLetterOrDigit() }) return null
        return code
    }

    fun seal(code: String, spec: TouchqueRequest.CodeReply, requestId: String): String {
        val peer = P256.publicKeyFromX963(spec.key)
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val shared = KeyAgreement.getInstance("ECDH").run { init(pair.private); doPhase(peer, true); generateSecret() }
        val key = Hkdf.sha256(shared, requestId.toByteArray(), "touchque-code-reply-v1".toByteArray(), 32)
        val sealed = AesGcm.seal(key, code.toByteArray(), "touchque-code-reply:$requestId".toByteArray())
        val combined = sealed.iv + sealed.ciphertext + sealed.tag
        return "v1.${B64.encodeUrl(P256.x963(pair.public as ECPublicKey))}.${B64.encodeUrl(combined)}"
    }
}
