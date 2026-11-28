package com.touchque.sdk.internal

import com.touchque.sdk.TouchqueConnectionState
import com.touchque.sdk.TouchqueRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID

/**
 * The socket reads only joined, key_exchange_ack (when its HMAC verifies) and error
 * in plain text. A request, its update or an outcome that is not encrypted with the
 * current session key never reaches the app, before or after the key exchange.
 * The test plays the Touchque server's side of the protocol.
 */
class SocketE2ETest {
    private val deviceId = "3f6c1f0e-device"
    private val secret = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private val sent = mutableListOf<String>()
    private val logs = mutableListOf<String>()
    private val events = mutableListOf<String>()
    private val errors = mutableListOf<String>()
    private val states = mutableListOf<TouchqueConnectionState>()
    private var serverSeq = 0

    private val client = SocketClient(
        "https://api.touchque.com",
        { DeviceCredentials(deviceId, secret) },
        OkHttpClient(),
        CoroutineScope(Dispatchers.Unconfined),
        debugLog = { logs += it },
        errorLog = { errors += it },
    ).apply {
        outgoing = { sent += it }
        listener = object : SocketListener {
            override fun onState(state: TouchqueConnectionState) { states += state }
            override fun onRequest(request: TouchqueRequest) { events += "request ${request.id} ${request.details.firstOrNull()?.value}" }
            override fun onRequestUpdate(id: String, risk: TouchqueRequest.Risk?, mirror: TouchqueRequest.Mirror?) { events += "update $id" }
            override fun onApproved(id: String, provisional: Boolean) { events += "approved $id" }
            override fun onRejected(id: String) { events += "rejected $id" }
            override fun onRefused(message: String, code: String?, requestId: String?, terminal: Boolean?) { events += "refused $code $requestId $terminal" }
        }
    }

    private fun frame(event: String, data: JSONObject) = "42" + JSONArray().put(event).put(data)

    private fun loginRequest(id: String, address: String) = JSONObject()
        .put("requestId", id).put("externalUsername", "ada@demo-shop.example").put("integrationId", "i1").put("type", "CHANGE_ADDRESS")
        .put("createdAt", Instant.now().toString()).put("expiresAt", Instant.now().plusSeconds(30).toString())
        .put("details", JSONArray().put(JSONObject().put("label", "New delivery address").put("value", address)))
        .put("approvalToken", "token-of-$id")

    /** Every event the SDK handles, in plain text, as an attacker in the stream would send them. */
    private fun plaintextFrames() = listOf(
        frame("login_request", loginRequest("r-fake", "1 Attacker Street")),
        frame("login_request_update", JSONObject().put("requestId", "r1").put("mirror", JSONObject().put("verdict", "none"))),
        frame("approve_success", JSONObject().put("requestId", "r1")),
        frame("reject_success", JSONObject().put("requestId", "r1")),
        // A plaintext body that claims to be encrypted, and one that names the flag as text.
        frame("approve_success", JSONObject().put("__e2e", true).put("requestId", "r1").put("seq", 99)),
        frame("approve_success", JSONObject().put("__e2e", "true").put("requestId", "r1")),
    )

    /** Engine.IO open, Socket.IO connect, the join answer: the client then sends its key_exchange. */
    private fun connectAndJoin(): String {
        client.handle("0{\"sid\":\"engine\",\"pingInterval\":25000,\"pingTimeout\":20000}")
        client.handle("40")
        client.handle(frame("joined", JSONObject().put("room", deviceId).put("type", "device")))
        val keyExchange = JSONArray(sent.last { it.startsWith("42[\"key_exchange\"") }.substring(2)).getJSONObject(1)
        assertEquals(2, keyExchange.getInt("v"))
        return keyExchange.getString("publicKey")
    }

    /** The server's answer, signed over the handshake as Touchque signs it; returns the session key and id. */
    private fun keyExchange(): Pair<ByteArray, String> {
        val clientPublic = connectAndJoin()
        val server = SocketE2E.generateKeyPair()
        val sid = UUID.randomUUID().toString()
        val sig = TQCrypto.hmacHex("key_exchange_ack.v2.$deviceId.$sid.$clientPublic.${server.publicKeySpki}", secret)
        client.handle(frame("key_exchange_ack", JSONObject().put("serverPublicKey", server.publicKeySpki).put("sessionId", sid).put("v", 2).put("sig", sig)))
        assertTrue("the session is up", client.isSecure)
        return SocketE2E.sessionKey(server.privateKey, clientPublic, sid)!! to sid
    }

    /** An event as the server encrypts it (AES-256-GCM, AAD tq-e2e-v2|s2c|event|session|seq). */
    private fun encrypted(event: String, payload: JSONObject, key: ByteArray, sid: String, seq: Int = ++serverSeq, aadEvent: String = event): String {
        val s = AesGcm.seal(key, payload.toString().toByteArray(), SocketE2E.aad("s2c", aadEvent, sid, seq))
        return frame(event, JSONObject().put("__e2e", true).put("encrypted", B64.encode(s.ciphertext)).put("iv", B64.encode(s.iv)).put("tag", B64.encode(s.tag)).put("seq", seq))
    }

    @Test
    fun connectedOnlyOnceTheKeyExchangeCompletes() {
        connectAndJoin()
        assertEquals("Socket.IO is connected, the encrypted channel is not", TouchqueConnectionState.CONNECTING, client.state)
        // A refused key exchange names no request: logged at error level, and the listener still hears it.
        client.handle(frame("error", JSONObject().put("message", "Timestamp out of range\n").put("code", "E2E_TIMESTAMP")))
        assertEquals(TouchqueConnectionState.CONNECTING, client.state)
        assertEquals(listOf("refused E2E_TIMESTAMP null null"), events)
        assertEquals(listOf("Touchque refused on the connection: E2E_TIMESTAMP Timestamp out of range"), errors)
        keyExchange()
        assertEquals(TouchqueConnectionState.CONNECTED, client.state)
        assertEquals(listOf(TouchqueConnectionState.CONNECTING, TouchqueConnectionState.CONNECTED), states)
    }

    @Test
    fun aRefusalOfARequestIsNotAConnectionError() {
        connectAndJoin()
        client.handle(frame("error", JSONObject().put("message", "Request expired").put("code", "REQUEST_EXPIRED").put("requestId", "r1").put("terminal", true)))
        assertEquals(listOf("refused REQUEST_EXPIRED r1 true"), events)
        assertEquals(emptyList<String>(), errors)
    }

    @Test
    fun plaintextEventsBeforeTheKeyExchangeProduceNoCallback() {
        connectAndJoin()
        assertFalse(client.isSecure)
        plaintextFrames().forEach(client::handle)
        assertEquals(emptyList<String>(), events)
        assertNull("a plaintext request's approval token is not kept", client.approvalToken("r-fake"))
    }

    @Test
    fun plaintextEventsAfterTheKeyExchangeProduceNoCallback() {
        keyExchange()
        plaintextFrames().forEach(client::handle)
        assertEquals(emptyList<String>(), events)
        assertNull(client.approvalToken("r-fake"))
    }

    @Test
    fun aDroppedEventIsLoggedByItsNameOnly() {
        keyExchange()
        plaintextFrames().forEach(client::handle)
        assertEquals(
            listOf("login_request", "login_request_update", "approve_success", "reject_success", "approve_success", "approve_success")
                .map { "Dropped a socket event that was not end-to-end encrypted: $it" },
            logs,
        )
        assertTrue("no payload in the log", logs.none { it.contains("Attacker") || it.contains("r1") || it.contains("token") })
    }

    @Test
    fun eventsEncryptedWithTheSessionKeyArrive() {
        val (key, sid) = keyExchange()
        client.handle(encrypted("login_request", loginRequest("r1", "12 Harbour Road"), key, sid))
        assertEquals("token-of-r1", client.approvalToken("r1"))
        client.handle(encrypted("login_request_update", JSONObject().put("requestId", "r1").put("mirror", JSONObject().put("verdict", "proxy").put("origin", "https://shop.example")), key, sid))
        client.handle(encrypted("approve_success", JSONObject().put("requestId", "r1"), key, sid))
        assertEquals(listOf("request r1 12 Harbour Road", "update r1", "approved r1"), events)
        assertNull("an outcome drops the approval token", client.approvalToken("r1"))
        assertEquals(emptyList<String>(), logs)
    }

    @Test
    fun aReplayedAMisboundOrAForeignEncryptedEventIsDropped() {
        val (key, sid) = keyExchange()
        val first = encrypted("approve_success", JSONObject().put("requestId", "r1"), key, sid)
        client.handle(first)
        client.handle(first) // the same sequence number again
        // Sealed for one event, sent as another.
        client.handle(encrypted("approve_success", JSONObject().put("requestId", "r2"), key, sid, aadEvent = "reject_success"))
        // Sealed with a key that is not this session's.
        client.handle(encrypted("approve_success", JSONObject().put("requestId", "r3"), ByteArray(32) { 7 }, sid))
        // Sealed for another session.
        client.handle(encrypted("approve_success", JSONObject().put("requestId", "r4"), key, "another-session"))
        assertEquals(listOf("approved r1"), events)
        assertEquals(4, logs.size)
    }

    @Test
    fun errorsStayPlainTextWithTheirRequestAndTerminalFlag() {
        client.handle(frame("error", JSONObject().put("message", "Rate limit exceeded")))
        keyExchange()
        client.handle(frame("error", JSONObject().put("message", "Verification service is temporarily unavailable. Please try again.")
            .put("code", "RISK_ENGINE_UNAVAILABLE").put("requestId", "r1").put("terminal", false)))
        client.handle(frame("error", JSONObject().put("message", "Challenge code mismatch").put("code", "CHALLENGE_MISMATCH").put("requestId", "r1").put("terminal", true)))
        assertEquals(listOf("refused null null null", "refused RISK_ENGINE_UNAVAILABLE r1 false", "refused CHALLENGE_MISMATCH r1 true"), events)
    }

    @Test
    fun aKeyExchangeAnswerWithoutTheServersSignatureIsRefused() {
        val clientPublic = connectAndJoin()
        val attacker = SocketE2E.generateKeyPair()
        val sid = UUID.randomUUID().toString()
        val wrong = TQCrypto.hmacHex("key_exchange_ack.v2.$deviceId.$sid.$clientPublic.${attacker.publicKeySpki}", "not-the-device-secret")
        client.handle(frame("key_exchange_ack", JSONObject().put("serverPublicKey", attacker.publicKeySpki).put("sessionId", sid).put("v", 2).put("sig", wrong)))
        assertFalse(client.isSecure)
        // What the attacker would encrypt with its own session key is not read either.
        val key = SocketE2E.sessionKey(attacker.privateKey, clientPublic, sid)!!
        client.handle(encrypted("approve_success", JSONObject().put("requestId", "r1"), key, sid))
        assertEquals(listOf("refused E2E_ACK_INVALID null null"), events)
    }

    @Test
    fun theClientEncryptsWhatItSends() {
        val (key, sid) = keyExchange()
        assertTrue(client.emitEncrypted("approve_login", JSONObject().put("requestId", "r1").put("approvalToken", "token-of-r1")))
        val envelope = JSONArray(sent.last().substring(2)).getJSONObject(1)
        assertEquals(true, envelope.get("__e2e"))
        assertFalse(sent.last().contains("token-of-r1"))
        val plain = AesGcm.open(
            key, B64.decode(envelope.getString("iv"))!!, B64.decode(envelope.getString("encrypted"))!!, B64.decode(envelope.getString("tag"))!!,
            SocketE2E.aad("c2s", "approve_login", sid, envelope.getInt("seq")),
        )!!
        assertEquals("token-of-r1", JSONObject(String(plain)).getString("approvalToken"))
    }
}
