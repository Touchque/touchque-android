package com.touchque.sdk.internal

import android.util.Log
import com.touchque.sdk.TouchqueConnectionState
import com.touchque.sdk.TouchqueException
import com.touchque.sdk.TouchqueRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CertificatePinner
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.pow

/*
 * HTTPS to the Touchque API: device-signed calls (HMAC over the body) and
 * TLS root-key pinning for touchque.com and its subdomains (a user-installed
 * CA can't read or change the traffic). Each response's Date header anchors the
 * offline code to Touchque's clock.
 */
internal class Api(private val baseUrl: String, private val storage: Storage) {
    val client: OkHttpClient = OkHttpClient.Builder()
        .certificatePinner(TlsPins.pinner())
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Unsigned (POST /mobile/enroll: the enrollment token is the credential). */
    suspend fun post(path: String, body: JSONObject): JSONObject = send("POST", path, body, signed = false)

    suspend fun signed(method: String, path: String, body: JSONObject? = null): JSONObject = send(method, path, body, signed = true)

    private suspend fun send(method: String, path: String, body: JSONObject?, signed: Boolean): JSONObject {
        val raw = body?.toString().orEmpty()
        val builder = Request.Builder().url(baseUrl.trimEnd('/') + path).header("Accept", "application/json")
        if (signed) {
            val deviceId = storage[Storage.Key.DEVICE_ID] ?: throw TouchqueException.notEnrolled()
            val secret = storage[Storage.Key.DEVICE_SECRET] ?: throw TouchqueException.notEnrolled()
            TQCrypto.signedHeaders(deviceId, secret, raw).forEach { (k, v) -> builder.header(k, v) }
        }
        builder.method(method, if (body != null) raw.toRequestBody("application/json".toMediaType()) else if (method == "GET") null else ByteArray(0).toRequestBody())
        val response = client.newCall(builder.build()).await()
        response.use {
            TimeAnchor.record(it.headers.getDate("Date")?.time)
            val text = it.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (!it.isSuccessful) {
                throw TouchqueException(
                    json.optString("code").ifEmpty { json.optString("error").ifEmpty { "http_${it.code}" } },
                    json.optString("message").ifEmpty { json.optString("error").ifEmpty { "Touchque answered ${it.code}" } },
                    it.code,
                    json.optString("feature").ifEmpty { null },
                )
            }
            return json
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) = cont.resume(response)
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(connectionError(e))
            }
        })
        cont.invokeOnCancellation { cancel() }
    }
}

/** A failed connection: `tls_pin_mismatch` when Touchque's certificate chain has none of the pinned keys, else `network`. */
internal fun connectionError(e: IOException): TouchqueException =
    if (TlsPins.isPinFailure(e)) {
        TouchqueException(
            "tls_pin_mismatch",
            "The connection to Touchque was refused: its certificate is not from a certificate authority Touchque uses. Another network may be intercepting the connection.",
        )
    } else {
        TouchqueException("network", e.message ?: "No connection to Touchque")
    }

/**
 * TLS pinning: a connection to touchque.com, or to any subdomain at any depth
 * (api.touchque.com, eu.api.touchque.com), must chain to one of these root keys
 * (SHA-256 of the SubjectPublicKeyInfo, base64): the Let's Encrypt (ISRG) roots
 * and the Google Trust Services roots. Touchque only moves its certificates
 * between these two certificate authorities. The list is fixtures/mobile-tls-pins.json;
 * the unit tests check that this code and that file name the same keys and hosts.
 * Any other host (a baseUrl outside touchque.com) uses the system's trust only.
 */
internal object TlsPins {
    /** OkHttp patterns: "**.touchque.com" is any depth of subdomains and touchque.com itself. */
    val hosts = listOf("touchque.com", "**.touchque.com")

    val pins = listOf(
        "C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M=", // ISRG Root X1
        "diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI=", // ISRG Root X2
        "sCkq5UWXjg+7mKu9lMhhYF5bGLsy7VI/UNW3tccdR7w=", // ISRG Root YE
        "fk6IOKit1ild5647BH06ujSIq5XbCgqlbYl6ANhhi88=", // ISRG Root YR
        "hxqRlPTu1bMS/0DITB1SSu0vd4u/8l8TjPgfaAp63Gc=", // GTS Root R1
        "mEflZT5enoR1FuXLgYYGqnVEoZvmf9c2bVBpiOjYQ0c=", // GTS Root R4
    )

    fun pinner(): CertificatePinner {
        // Not inside Builder().apply {}: there `pins` would be the builder's own (empty) list.
        val builder = CertificatePinner.Builder()
        for (host in hosts) for (pin in pins) builder.add(host, "sha256/$pin")
        return builder.build()
    }

    /** OkHttp's CertificatePinner refuses a chain with SSLPeerUnverifiedException("Certificate pinning failure!…"). */
    fun isPinFailure(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(8)
        .any { it is SSLPeerUnverifiedException && it.message.orEmpty().startsWith("Certificate pinning failure") }
}

/** The hosts a debuggable build may reach over plain http: this computer as the emulator or `adb reverse` sees it. */
private val LOCAL_HTTP_HOSTS = setOf("localhost", "127.0.0.1", "::1", "10.0.2.2")

/**
 * The API address as the SDK uses it, or null when it is refused: https:// to any
 * host; plain http:// only in a debuggable build and only to localhost, 127.0.0.1,
 * ::1 or 10.0.2.2. Not even localhost in a release build: any app on the phone can
 * listen there, and the enrollment answer carries the device secret. Scheme and host
 * are compared case-insensitively and returned in lowercase, without a trailing "/".
 */
internal fun normalizeBaseUrl(baseUrl: String, debuggable: Boolean): String? {
    val url = baseUrl.trim().toHttpUrlOrNull() ?: return null // only http and https parse; scheme and host come back lowercase
    val allowed = url.isHttps || (debuggable && url.host in LOCAL_HTTP_HOSTS)
    return if (allowed) url.toString().trimEnd('/') else null
}

/** The socket address of a normalized API address: https → wss, http → ws; anything else has none. */
internal fun socketUrl(baseUrl: String): String? {
    val rest = when {
        baseUrl.startsWith("https://") -> "wss://" + baseUrl.removePrefix("https://")
        baseUrl.startsWith("http://") -> "ws://" + baseUrl.removePrefix("http://")
        else -> return null
    }
    return rest.trimEnd('/') + "/socket.io/?EIO=4&transport=websocket"
}

internal interface SocketListener {
    fun onState(state: TouchqueConnectionState)
    fun onRequest(request: TouchqueRequest)
    fun onRequestUpdate(id: String, risk: TouchqueRequest.Risk?, mirror: TouchqueRequest.Mirror?)
    fun onApproved(id: String, provisional: Boolean)
    fun onRejected(id: String)
    /** The server's plain `error` event: { message, code?, requestId?, terminal? } */
    fun onRefused(message: String, code: String?, requestId: String?, terminal: Boolean?)
}

/** What the socket signs with: the enrollment's device id and secret. */
internal class DeviceCredentials(val deviceId: String, val secret: String)

/**
 * A minimal Engine.IO v4 / Socket.IO v4 client over OkHttp's WebSocket,
 * speaking the Touchque device protocol: HMAC-signed join, X25519 key
 * exchange whose answer the server signs over the handshake, then AES-256-GCM
 * events whose AAD binds direction, event, session and sequence number.
 * Only three events are read in plain text: `joined`, `key_exchange_ack` (used
 * only when its HMAC verifies) and `error`. Every other event must be encrypted
 * with the current session key, or it is dropped: a request, its update or an
 * outcome never comes from outside the encrypted channel, and approvals never
 * travel outside it. Callbacks run on the main thread.
 */
internal class SocketClient(
    private val baseUrl: String,
    private val credentials: () -> DeviceCredentials?,
    private val client: OkHttpClient,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val debugLog: (String) -> Unit = { Log.d("Touchque", it) },
    private val errorLog: (String) -> Unit = { Log.e("Touchque", it) },
) {
    var listener: SocketListener? = null
    var state = TouchqueConnectionState.DISCONNECTED
        private set(value) {
            if (field != value) { field = value; listener?.onState(value) }
        }
    val isSecure: Boolean get() = sessionKey != null

    /** Where frames go: the open WebSocket (the unit tests read them here). */
    internal var outgoing: (String) -> Unit = { socket?.send(it) }

    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var attempts = 0
    private var intentional = false
    private var ecdhPrivate: ByteArray? = null
    private var ecdhPublic: String? = null
    private var sessionKey: ByteArray? = null
    private var sessionId: String? = null
    private var sendSeq = 0
    private var recvSeq = 0
    private val approvalTokens = mutableMapOf<String, String>()
    private val onSecure = mutableListOf<() -> Unit>()

    fun connect() {
        if (state == TouchqueConnectionState.CONNECTED || state == TouchqueConnectionState.CONNECTING) return
        if (credentials() == null) return
        intentional = false
        attempts = 0
        state = TouchqueConnectionState.CONNECTING
        open()
    }

    fun whenSecure(body: () -> Unit) {
        if (isSecure) body() else { onSecure.add(body); connect() }
    }

    fun disconnect() {
        intentional = true
        reconnectJob?.cancel()
        socket?.close(1001, null)
        socket = null
        reset()
        state = TouchqueConnectionState.DISCONNECTED
    }

    fun approvalToken(requestId: String): String? = approvalTokens[requestId]

    private fun open() {
        socket?.cancel()
        // configure() refused any other address, so there always is one.
        val url = socketUrl(baseUrl) ?: return
        socket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch { if (webSocket === socket) handle(text) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch { if (webSocket === socket && !intentional) scheduleReconnect() }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scope.launch { if (webSocket === socket && !intentional) scheduleReconnect() }
            }
        })
    }

    /** One Engine.IO frame from the server (main thread). */
    internal fun handle(text: String) {
        when {
            text.startsWith("0") -> sendRaw("40")
            text == "2" -> sendRaw("3")
            text.startsWith("4") -> {
                val p = text.substring(1)
                when {
                    // Socket.IO is connected; CONNECTED waits for the key exchange (see ack).
                    p.startsWith("0") -> { state = TouchqueConnectionState.CONNECTING; attempts = 0; join() }
                    p.startsWith("2") -> runCatching { JSONArray(p.substring(1)) }.getOrNull()?.let { event(it.optString(0), if (it.length() > 1) it.opt(1) else null) }
                }
            }
        }
    }

    private fun event(name: String, data: Any?) {
        when (name) {
            // The only plain-text events.
            "joined" -> keyExchange()
            "key_exchange_ack" -> (data as? JSONObject)?.let { ack(it.optString("serverPublicKey"), it.optString("sessionId"), it.optInt("v", 1), it.optString("sig")) }
            "error" -> {
                val obj = data as? JSONObject
                val message = obj?.optString("message")?.takeIf { it.isNotEmpty() } ?: "Unknown error"
                val code = obj?.optString("code")?.takeIf { it.isNotEmpty() }
                val requestId = obj?.optString("requestId")?.takeIf { it.isNotEmpty() }
                // A refusal of no request (the key exchange, the join...): no request to end, but never silent.
                if (requestId == null) errorLog("Touchque refused on the connection: ${loggable(code ?: "-")} ${loggable(message)}")
                listener?.onRefused(message, code, requestId, obj?.opt("terminal") as? Boolean)
            }
            else -> {
                val obj = decrypt(data, name)
                if (obj == null) {
                    debugLog("Dropped a socket event that was not end-to-end encrypted: ${printable(name)}")
                    return
                }
                encrypted(name, obj)
            }
        }
    }

    /** An event that came in encrypted with the current session key. */
    private fun encrypted(name: String, obj: JSONObject) {
        when (name) {
            "login_request" -> {
                val request = RequestParsing.parse(obj) ?: return
                obj.optString("approvalToken").takeIf { it.isNotEmpty() }?.let { approvalTokens[request.id] = it }
                listener?.onRequest(request)
            }
            "login_request_update" -> {
                val id = obj.optString("requestId").takeIf { it.isNotEmpty() } ?: return
                listener?.onRequestUpdate(id, RequestParsing.risk(obj.optJSONObject("riskContext")), RequestParsing.mirror(obj.optJSONObject("mirror")))
            }
            "approve_success" -> {
                val id = obj.optString("requestId").takeIf { it.isNotEmpty() } ?: return
                approvalTokens.remove(id)
                listener?.onApproved(id, RequestParsing.isTrue(obj.opt("provisional")))
            }
            "reject_success" -> {
                val id = obj.optString("requestId").takeIf { it.isNotEmpty() } ?: return
                approvalTokens.remove(id)
                listener?.onRejected(id)
            }
            // Other encrypted events are not this SDK's.
        }
    }

    private fun join() {
        val c = credentials() ?: return
        val ts = TQCrypto.timestamp()
        val nonce = TQCrypto.nonce()
        emit("join", JSONObject().put("deviceId", c.deviceId).put("ts", ts).put("nonce", nonce).put("sig", TQCrypto.socketJoinSignature(c.deviceId, ts, nonce, c.secret)))
    }

    private fun keyExchange() {
        val c = credentials() ?: return
        val pair = SocketE2E.generateKeyPair()
        ecdhPrivate?.fill(0)
        ecdhPrivate = pair.privateKey
        ecdhPublic = pair.publicKeySpki
        val ts = TQCrypto.timestamp()
        emit("key_exchange", JSONObject().put("v", 2).put("publicKey", pair.publicKeySpki).put("deviceId", c.deviceId).put("ts", ts)
            .put("sig", TQCrypto.keyExchangeSignature(c.deviceId, ts, pair.publicKeySpki, c.secret)))
    }

    /** An unsigned or wrongly signed answer (maybe a man in the middle's key) is refused. */
    private fun ack(serverPublic: String, sid: String, version: Int, signature: String) {
        val priv = ecdhPrivate ?: return
        val clientPublic = ecdhPublic ?: return
        val c = credentials()
        val ok = version == 2 && signature.isNotEmpty() && sid.isNotEmpty() && c != null &&
            TQCrypto.verifyKeyExchangeAck(c.deviceId, sid, clientPublic, serverPublic, signature, c.secret)
        val key = if (ok) SocketE2E.sessionKey(priv, serverPublic, sid) else null
        if (key == null) {
            reset()
            errorLog("Touchque refused on the connection: E2E_ACK_INVALID The key exchange answer could not be verified.")
            listener?.onRefused("The Touchque server could not be verified.", "E2E_ACK_INVALID", null, null)
            return
        }
        sessionKey?.fill(0)
        sessionKey = key
        sessionId = sid
        sendSeq = 0
        recvSeq = 0
        priv.fill(0)
        ecdhPrivate = null
        ecdhPublic = null
        state = TouchqueConnectionState.CONNECTED
        val waiting = onSecure.toList()
        onSecure.clear()
        waiting.forEach { it() }
    }

    /** The event's payload, or null unless it is marked __e2e, a session is up and AES-GCM opens it with a newer sequence number. */
    private fun decrypt(data: Any?, event: String): JSONObject? {
        val obj = data as? JSONObject ?: return null
        if (obj.opt("__e2e") != true) return null
        val key = sessionKey ?: return null
        val sid = sessionId ?: return null
        val seq = obj.optInt("seq", -1)
        if (seq <= recvSeq) return null
        val plain = AesGcm.open(
            key, B64.decode(obj.optString("iv")) ?: return null, B64.decode(obj.optString("encrypted")) ?: return null,
            B64.decode(obj.optString("tag")) ?: return null, SocketE2E.aad("s2c", event, sid, seq),
        ) ?: return null
        // Only a verified message moves the counter.
        recvSeq = seq
        return runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
    }

    /** Sends an encrypted event; without an encrypted session nothing is sent. */
    fun emitEncrypted(name: String, payload: JSONObject): Boolean {
        val key = sessionKey ?: return false
        val sid = sessionId ?: return false
        sendSeq += 1
        val sealed = AesGcm.seal(key, payload.toString().toByteArray(Charsets.UTF_8), SocketE2E.aad("c2s", name, sid, sendSeq))
        emit(name, JSONObject().put("__e2e", true).put("encrypted", B64.encode(sealed.ciphertext)).put("iv", B64.encode(sealed.iv))
            .put("tag", B64.encode(sealed.tag)).put("seq", sendSeq))
        return true
    }

    private fun emit(name: String, data: Any) = sendRaw("42" + JSONArray().put(name).put(data))
    private fun sendRaw(text: String) = outgoing(text)

    private fun reset() {
        ecdhPrivate?.fill(0)
        ecdhPrivate = null
        ecdhPublic = null
        sessionKey?.fill(0)
        sessionKey = null
        sessionId = null
        sendSeq = 0
        recvSeq = 0
        approvalTokens.clear()
    }

    /** 1, 2, 4, 8, 15 s…, then a 30 s pause. */
    private fun scheduleReconnect() {
        socket?.cancel()
        socket = null
        reset()
        reconnectJob?.cancel()
        attempts += 1
        state = TouchqueConnectionState.RECONNECTING
        val delaySeconds = if (attempts > 15) 30.0 else min(2.0.pow(attempts - 1), 15.0)
        if (attempts > 15) attempts = 0
        reconnectJob = scope.launch { delay((delaySeconds * 1000).toLong()); open() }
    }

    /** An event name from the wire, safe for one log line. */
    private fun printable(name: String) = name.filter { it in ' '..'~' }.take(64).ifEmpty { "?" }

    /** The server's text for one log line: printable ASCII only, at most 200 characters. */
    private fun loggable(text: String) = text.filter { it in ' '..'~' }.take(200)
}
