package com.touchque.sdk

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.touchque.sdk.internal.Api
import com.touchque.sdk.internal.B64
import com.touchque.sdk.internal.Biometrics
import com.touchque.sdk.internal.CodeReplyCrypto
import com.touchque.sdk.internal.CoachingSignals
import com.touchque.sdk.internal.DeviceCredentials
import com.touchque.sdk.internal.HardwareKey
import com.touchque.sdk.internal.Integrity
import com.touchque.sdk.internal.OfflineConfig
import com.touchque.sdk.internal.OfflineCrypto
import com.touchque.sdk.internal.OfflineKey
import com.touchque.sdk.internal.Posture
import com.touchque.sdk.internal.SocketClient
import com.touchque.sdk.internal.SocketListener
import com.touchque.sdk.internal.Storage
import com.touchque.sdk.internal.TQCrypto
import com.touchque.sdk.internal.TimeAnchor
import com.touchque.sdk.internal.VishingShield
import com.touchque.sdk.internal.normalizeBaseUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Touchque Mobile SDK: your app becomes the approver of your users.
 *
 * Your backend asks Touchque for a one-time enrollment token
 * (POST /mobile/enrollments) for a signed-in user; the app hands it to
 * [enroll]. From then on every request your backend sends (/login/request: a
 * sign-in, a new delivery address, a payment, an AI agent's request…) reaches
 * this app over an end-to-end encrypted connection, and the user approves it
 * with BiometricPrompt; the Android Keystore signs exactly what was shown.
 *
 * ```
 * Touchque.configure(context, Touchque.Config())          // Application.onCreate
 * Touchque.enroll(tokenFromYourBackend)                    // from a coroutine
 * // FirebaseMessagingService.onNewToken: Touchque.setPushToken(token)
 * // FirebaseMessagingService.onMessageReceived: Touchque.handlePush(message.data)
 * ```
 * Show requests with `TouchqueApprovalHost` (Compose), or observe [requests]
 * and call [approve] / [reject].
 *
 * The Mobile SDK must be enabled for your Touchque workspace: until it is, the
 * SDK's own calls get `feature_off`. [enroll] throws it, a [TouchqueException]
 * whose [TouchqueException.featureRefusal] is [TouchqueFeatureRefusal.OFF];
 * [refreshEnrollment] leaves the enrollment as it is.
 */
object Touchque {
    const val VERSION = BuildConfig.SDK_VERSION

    /**
     * @param baseUrl Touchque API (default https://api.touchque.com, TLS root-key
     * pinned for touchque.com and its subdomains). https:// to any host; plain
     * http:// only in a debuggable build, and only to localhost, 127.0.0.1, ::1 or
     * 10.0.2.2. [configure] refuses anything else with `insecure_base_url`.
     */
    data class Config(
        val baseUrl: String = "https://api.touchque.com",
        /** The BiometricPrompt title for a request. */
        val promptTitle: (TouchqueRequest) -> String = { "Approve: ${it.title}" },
        /** Stay connected while the app is in the foreground (requests arrive without a push). */
        val connectInForeground: Boolean = true,
    )

    private val _enrollment = MutableStateFlow<TouchqueEnrollment?>(null)
    /** The user this app approves for; null before [enroll] or after the enrollment ended. */
    val enrollment: StateFlow<TouchqueEnrollment?> = _enrollment.asStateFlow()
    private val _requests = MutableStateFlow<List<TouchqueRequest>>(emptyList())
    /** Requests waiting for the user, newest first. */
    val requests: StateFlow<List<TouchqueRequest>> = _requests.asStateFlow()
    private val _connection = MutableStateFlow(TouchqueConnectionState.DISCONNECTED)
    val connectionState: StateFlow<TouchqueConnectionState> = _connection.asStateFlow()
    private val _due = MutableStateFlow<TouchqueReconfirmation?>(null)
    /** An approval given during a call whose "Was this you?" is due now. */
    val dueReconfirmation: StateFlow<TouchqueReconfirmation?> = _due.asStateFlow()
    private val _onCall = MutableStateFlow(false)
    /** A call is going on (refreshed when a request arrives). */
    val onCall: StateFlow<Boolean> = _onCall.asStateFlow()
    private val _keysLost = MutableStateFlow(false)
    /** The Keystore key is gone (the screen lock was removed): the user must enrol again. */
    val keysLost: StateFlow<Boolean> = _keysLost.asStateFlow()

    /** Called for each new request. */
    var onRequest: ((TouchqueRequest) -> Unit)? = null
    /** Called when a request ended. */
    var onOutcome: ((String, TouchqueOutcome) -> Unit)? = null
    /** The enrollment ended on the server (replaced, removed, signed out). */
    var onUnenrolled: ((String) -> Unit)? = null

    private lateinit var appContext: Context
    private lateinit var config: Config
    private lateinit var storage: Storage
    private lateinit var api: Api
    private lateinit var socket: SocketClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val waiters = mutableMapOf<String, CompletableDeferred<TouchqueOutcome>>()
    private val approving = mutableMapOf<String, Pair<TouchqueRequest, String?>>()
    private var needsOfflineProof = false
    private var foreground = false
    private var debuggable = false

    val isConfigured: Boolean get() = ::config.isInitialized
    val isEnrolled: Boolean get() = _enrollment.value != null

    // ── Setup ───────────────────────────────────────────────────────────────

    /**
     * Call once, in Application.onCreate. A second call (a React Native reload
     * with other settings) replaces the settings and closes the old connection.
     * Throws a [TouchqueException] with code `insecure_base_url` for a baseUrl it
     * refuses: anything but https://, except plain http:// to localhost, 127.0.0.1,
     * ::1 or 10.0.2.2 in a debuggable build. The scheme and host are lowercased once,
     * here; [Config.baseUrl] of the stored settings is that address.
     */
    fun configure(context: Context, config: Config = Config()) {
        val debuggableApp = isDebuggable(context.applicationInfo.flags)
        val baseUrl = normalizeBaseUrl(config.baseUrl, debuggableApp) ?: throw TouchqueException(
            "insecure_base_url",
            "The Touchque baseUrl must be an https:// address (plain http:// only to localhost, 127.0.0.1, ::1 or 10.0.2.2 in a debuggable build).",
        )
        val again = isConfigured
        if (again) {
            socket.disconnect()
            socket.listener = null
        }
        debuggable = debuggableApp
        appContext = context.applicationContext
        this.config = config.copy(baseUrl = baseUrl)
        storage = Storage(appContext)
        api = Api(baseUrl, storage)
        val store = storage
        socket = SocketClient(baseUrl, {
            val id = store[Storage.Key.DEVICE_ID]
            val secret = store[Storage.Key.DEVICE_SECRET]
            if (id != null && secret != null) DeviceCredentials(id, secret) else null
        }, api.client)
        socket.listener = socketListener
        TimeAnchor.init(appContext)
        CoachingSignals.init(appContext)
        _enrollment.value = storage[Storage.Key.ENROLLMENT]?.let { parseEnrollment(it) }
        if (!again) {
            CoachingSignals.addCallEndedListener { scope.launch { checkSecondThought() } }
            ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        } else if (foreground && _enrollment.value != null && config.connectInForeground) {
            socket.connect()
        }
        if (_enrollment.value != null) scope.launch { sync() }
    }

    // Registered once; it reads the current config and socket.
    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            foreground = true
            if (_enrollment.value != null && config.connectInForeground) socket.connect()
            scope.launch { refreshEnrollment(); checkSecondThought() }
        }

        override fun onStop(owner: LifecycleOwner) {
            foreground = false
            socket.disconnect()
        }
    }

    private fun requireConfigured() {
        check(isConfigured) { "Touchque is not configured. Call Touchque.configure(context) first." }
    }

    // ── Enrollment ──────────────────────────────────────────────────────────

    /**
     * Makes this app the approver of the user your backend issued [token] for.
     * Creates the Keystore key (attested when the phone can), and links it in
     * one step. A token works once. When the key can't be made (Android 10 or
     * older, no screen lock yet, a Keystore error) it enrols without it:
     * [TouchqueEnrollment.hardwareKey] is false, and for as long as this enrollment
     * lasts approvals are proved with the device secret after BiometricPrompt.
     * Throws [TouchqueException]: `already_enrolled`, a server code, or
     * `feature_off` ([TouchqueException.featureRefusal] set) while the Mobile SDK
     * is switched off on Touchque.
     */
    suspend fun enroll(token: String): TouchqueEnrollment {
        requireConfigured()
        if (_enrollment.value != null) throw TouchqueException("already_enrolled", "This app is already enrolled. Unenroll first.")
        storage.clear() // keeps the push token, read just below
        val body = JSONObject().put("enrollmentToken", token).put("platform", "android").put("sdkVersion", VERSION).put("appId", appContext.packageName)
        storage[Storage.Key.PUSH_TOKEN]?.let { body.put("pushToken", it) }
        if (HardwareKey.isAvailable) {
            runCatching { HardwareKey.create(TQCrypto.androidEnrollChallenge(token)) }.getOrNull()?.let { (publicKey, chain) ->
                body.put("publicKey", publicKey)
                chain?.let { body.put("attestation", JSONObject().put("platform", "android").put("certChain", JSONArray(it))) }
            }
        }
        val r = try {
            api.post("/mobile/enroll", body)
        } catch (e: TouchqueException) {
            HardwareKey.delete()
            throw e
        }
        val integration = r.optJSONObject("integration") ?: JSONObject()
        val hw = r.optJSONObject("hardwareKey") ?: JSONObject()
        val enrolled = TouchqueEnrollment(
            deviceId = r.getString("deviceId"),
            externalUsername = r.getString("externalUsername"),
            integrationId = r.getString("integrationId"),
            companyName = integration.optString("companyName"),
            brandColor = integration.optString("color", "#007AFF"),
            hardwareKey = hw.optBoolean("registered", false),
            attestation = hw.optString("attestation").takeIf { it.isNotEmpty() && it != "null" },
        )
        storage[Storage.Key.DEVICE_ID] = enrolled.deviceId
        storage[Storage.Key.DEVICE_SECRET] = r.getString("deviceSecret")
        storage[Storage.Key.ENROLLMENT] = enrollmentJson(enrolled)
        integration.optString("logo").takeIf { it.startsWith("data:") }?.let { BrandLogo.save(appContext, it) }
        _enrollment.value = enrolled
        _keysLost.value = false
        if (foreground && config.connectInForeground) socket.connect()
        sync()
        return enrolled
    }

    /** The user signs out of your app: this phone stops approving for them. */
    suspend fun unenroll() {
        if (!isConfigured) return
        if (_enrollment.value != null) runCatching { api.signed("POST", "/mobile/me/unenroll", JSONObject()) }
        clearLocal("signed_out")
    }

    /** Asks Touchque whether this phone is still the user's approver. */
    suspend fun refreshEnrollment() {
        if (!isConfigured || _enrollment.value == null) return
        try {
            val me = api.signed("GET", "/mobile/me")
            if (!me.optBoolean("enrolled", true)) clearLocal(me.optString("reason", "unlinked"))
        } catch (e: TouchqueException) {
            if (meansUnlinked(e)) clearLocal("unlinked")
        }
    }

    /**
     * Only an answer saying this device is gone ends the enrollment. Other
     * 401/403s pass: a phone clock more than 60 s off (TIMESTAMP_EXPIRED), a
     * reused nonce, the firewall's ACCESS_DENIED for a carrier IP, a feature
     * refusal. Deleting the keys for those would leave the user's approver on
     * Touchque's side with a phone that can no longer approve.
     */
    internal fun meansUnlinked(e: TouchqueException): Boolean = e.code in UNLINKED

    private val UNLINKED = setOf("not_mobile_device", "DEVICE_NOT_REGISTERED", "DEVICE_SECRET_MISSING", "SIGNATURE_INVALID")

    private fun clearLocal(reason: String) {
        val was = _enrollment.value != null
        socket.disconnect()
        storage.clear()
        HardwareKey.delete()
        OfflineKey.delete()
        SecondThought.clear(appContext)
        BrandLogo.clear(appContext)
        _enrollment.value = null
        _requests.value = emptyList()
        _due.value = null
        if (was) onUnenrolled?.invoke(reason)
    }

    private suspend fun sync() {
        refreshEnrollment()
        if (_enrollment.value == null) return
        if (HardwareKey.exists && HardwareKey.isInvalidated) {
            _keysLost.value = true
            runCatching { api.signed("POST", "/device/hardware-key/lost", JSONObject().put("reason", "key_invalidated")) }
            return
        }
        runCatching {
            api.signed("POST", "/device/integrity", JSONObject()
                .put("jailbroken", Integrity.isRooted(appContext)).put("tampered", false).put("proxy", Integrity.isProxyConfigured())
                .put("debugger", Integrity.isBeingDebugged(appContext)).put("simulator", Integrity.isEmulator())
                .put("appVersion", Posture.appVersion(appContext) ?: "").put("osVersion", android.os.Build.VERSION.RELEASE))
        }
        storage[Storage.Key.PUSH_TOKEN]?.let { sendPushToken(it) }
        syncOfflineKey()
        checkSecondThought()
    }

    private suspend fun syncOfflineKey() {
        val publicKey = OfflineKey.publicKey() ?: return
        try {
            pinOffline(api.signed("POST", "/device/offline-key", JSONObject().put("publicKey", publicKey)))
            needsOfflineProof = false
        } catch (e: TouchqueException) {
            if (e.status == 409 && e.code == "offline_key_proof_required") needsOfflineProof = HardwareKey.exists
        }
    }

    private fun pinOffline(r: JSONObject) {
        if (r.has("kid")) storage[Storage.Key.OFFLINE_CONFIG] = JSONObject().put("kid", r.getString("kid")).put("kem", r.getString("serverKemPublic")).toString()
    }

    /** Within the approval's authentication window: the hardware key signs the offline key. */
    private suspend fun enrollOfflineKeyWithProof() {
        if (!needsOfflineProof) return
        val deviceId = _enrollment.value?.deviceId ?: return
        val publicKey = OfflineKey.publicKey() ?: return
        needsOfflineProof = false
        runCatching {
            val challenge = api.signed("POST", "/device/hardware-key/challenge", JSONObject()).getString("challenge")
            val signature = HardwareKey.sign(TQCrypto.offlineKeyMessage(deviceId, challenge, publicKey)) ?: error("no signature")
            pinOffline(api.signed("POST", "/device/offline-key", JSONObject().put("publicKey", publicKey).put("challenge", challenge).put("signature", signature)))
        }.onFailure { needsOfflineProof = true }
    }

    // ── Push (your FCM, your keys) ──────────────────────────────────────────

    /** Hand over your app's FCM token: Touchque puts it in the MOBILE_PUSH webhook. */
    fun setPushToken(token: String) {
        requireConfigured()
        storage[Storage.Key.PUSH_TOKEN] = token
        if (_enrollment.value != null) scope.launch { sendPushToken(token) }
    }

    private suspend fun sendPushToken(token: String) {
        runCatching { api.signed("POST", "/device/push-token", JSONObject().put("pushToken", token).put("platform", "android")) }
    }

    /** Whether an FCM data map is Touchque's (the "touchque" key your backend copied from the webhook). */
    fun isTouchquePush(data: Map<String, String>): Boolean = pushPayload(data) != null

    /**
     * Pass every FCM data message here. Returns false when it is not
     * Touchque's. The request itself comes over the encrypted connection, never in the push.
     */
    fun handlePush(data: Map<String, String>): Boolean {
        val p = pushPayload(data) ?: return false
        if (!isConfigured) return true
        val enrolled = _enrollment.value ?: return true
        if (p.optString("did") != enrolled.deviceId) return true
        socket.connect()
        return true
    }

    private fun pushPayload(data: Map<String, String>): JSONObject? =
        data["touchque"]?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { it.has("v") }

    fun connect() {
        if (isConfigured && _enrollment.value != null && !_keysLost.value) socket.connect()
    }

    fun disconnect() {
        if (isConfigured) socket.disconnect()
    }

    // ── Decisions ───────────────────────────────────────────────────────────

    /**
     * Approves [request] after BiometricPrompt (strong biometrics or the screen
     * lock). [number]: what the other screen shows (number matching). [code]:
     * the code the user received, when the request asks for one. [answers]:
     * yes (true) / no (false) to each of `request.questions`, by question id.
     * The Keystore key signs the request, its type, the number and the
     * details as shown; the call context, the answers and the phone's posture
     * are signed in the same unlock.
     */
    suspend fun approve(
        activity: FragmentActivity, request: TouchqueRequest, number: String? = null, code: String? = null,
        answers: Map<String, Boolean> = emptyMap(),
    ): TouchqueOutcome {
        requireConfigured()
        if (_enrollment.value == null) throw TouchqueException.notEnrolled()
        val current = _requests.value.firstOrNull { it.id == request.id } ?: request
        if (current.mirror?.isPhishing == true) throw TouchqueException("phishing_site", "This request came from a fake site and cannot be approved.")
        var typed: String? = null
        if (current.asksNumber) {
            val digits = number.orEmpty().filter { it.isDigit() }
            if (digits.length != current.numberDigits) throw TouchqueException("invalid_number", "Type the number shown on the other screen.")
            typed = digits
        }
        val answered = if (current.questions.isEmpty()) null
        else TQCrypto.answersString(current.questions, answers) ?: throw TouchqueException("unanswered_questions", "Answer every question first.")
        var reply: String? = null
        current.codeReply?.let { spec ->
            val clean = CodeReplyCrypto.clean(code.orEmpty(), spec) ?: throw TouchqueException("invalid_code", "The code is not valid.")
            reply = CodeReplyCrypto.seal(clean, spec, current.id)
        }
        if (!Biometrics.authenticate(activity, config.promptTitle(current), current.companyName.ifEmpty { null })) throw TouchqueException.cancelled()
        // Taken after the user authenticated: what was true at the moment of the tap.
        val ctx = if (current.callAware) CoachingSignals.snapshot().canonical else null
        val payload = JSONObject().put("requestId", current.id)
        if (HardwareKey.exists) {
            val sig = HardwareKey.sign(TQCrypto.approvalMessage(current.id, current.type, typed, current.details)) ?: throw TouchqueException.hardwareKey()
            payload.put("hardwareSig", sig)
            ctx?.let { c -> HardwareKey.sign(VishingShield.ctxMessage(current.id, c))?.let { payload.put("ctxSig", it) } }
            answered?.let { a -> payload.put("answersSig", HardwareKey.sign(TQCrypto.answersMessage(current.id, a)) ?: throw TouchqueException.hardwareKey()) }
            Posture.snapshot(appContext, VERSION)?.let { posture ->
                HardwareKey.sign(TQCrypto.postureMessage(current.id, posture))?.let { payload.put("posture", posture).put("postureSig", it) }
            }
            if (needsOfflineProof) scope.launch { enrollOfflineKeyWithProof() }
        }
        ctx?.let { payload.put("ctx", it) }
        typed?.let { payload.put("challengeCode", it) }
        reply?.let { payload.put("reply", it) }
        answered?.let { payload.put("answers", it) }
        storage[Storage.Key.DEVICE_SECRET]?.let { secret ->
            val ts = TQCrypto.timestamp()
            payload.put("biometricTs", ts).put("biometricSig", TQCrypto.biometricApprovalSignature(current.id, ts, secret))
        }
        // A provisional approval is asked about again later: because of the call / shared screen, or of an answer.
        val coached = ctx != null && listOf("call=active", "call=recent", "capture=1", "remote=1").any { ctx.contains(it) }
        approving[current.id] = current to (if (coached || answered == null) ctx else "answers")
        return send("approve_login", current.id, payload)
    }

    /** Rejects [request]. NOT_ME and COACHED also freeze approvals and tell your backend. */
    suspend fun reject(request: TouchqueRequest, reason: TouchqueRejectReason = TouchqueRejectReason.DECLINE): TouchqueOutcome {
        requireConfigured()
        if (_enrollment.value == null) throw TouchqueException.notEnrolled()
        val payload = JSONObject().put("requestId", request.id)
        reason.wire?.let { payload.put("reason", it) }
        return send("reject_login", request.id, payload)
    }

    private suspend fun send(event: String, requestId: String, payload: JSONObject): TouchqueOutcome {
        val deferred = CompletableDeferred<TouchqueOutcome>()
        waiters.put(requestId, deferred)?.complete(TouchqueOutcome.Refused("SUPERSEDED", "Another answer was sent."))
        socket.whenSecure {
            socket.approvalToken(requestId)?.let { payload.put("approvalToken", it) }
            if (!socket.emitEncrypted(event, payload)) finish(requestId, TouchqueOutcome.Refused("NOT_CONNECTED", "No secure connection to Touchque. Try again."))
        }
        return withTimeoutOrNull(25_000) { deferred.await() }
            ?: TouchqueOutcome.Refused("TIMEOUT", "Touchque did not answer in time. Try again.").also { finish(requestId, it) }
    }

    private fun finish(requestId: String, outcome: TouchqueOutcome) {
        val waiter = waiters.remove(requestId) ?: return
        if (outcome is TouchqueOutcome.Approved && outcome.provisional) {
            approving[requestId]?.let { (r, ctx) ->
                SecondThought.add(appContext, TouchqueReconfirmation(requestId, r.title, r.companyName, System.currentTimeMillis(), ctx))
                scope.launch { delay(SecondThought.REMINDER_MS + 1000); checkSecondThought() }
            }
        }
        approving.remove(requestId)
        if (!outcome.isRetryable) _requests.value = _requests.value.filterNot { it.id == requestId }
        onOutcome?.invoke(requestId, outcome)
        waiter.complete(outcome)
    }

    // ── Second Thought ("Was this you?") ────────────────────────────────────

    /**
     * Answers a due reconfirmation. yes: signed "it was me" (refused while a
     * call is still going on). no: taken back as coached, approvals freeze
     * and your backend is told.
     */
    suspend fun reconfirm(activity: FragmentActivity, item: TouchqueReconfirmation, yes: Boolean) {
        requireConfigured()
        if (yes && CoachingSignals.isCallActive()) throw TouchqueException("call_active", "Finish the call first.", 409)
        if (!Biometrics.authenticate(activity, if (yes) "Confirm it was you" else "Take it back", item.title)) throw TouchqueException.cancelled()
        val body = JSONObject()
        if (yes) {
            val ctx = CoachingSignals.snapshot().canonical
            body.put("ctx", ctx)
            if (HardwareKey.exists) body.put("signature", HardwareKey.sign(VishingShield.reconfirmMessage(item.requestId, ctx)) ?: throw TouchqueException.hardwareKey())
        } else {
            body.put("reason", "COACHED")
            if (HardwareKey.exists) body.put("signature", HardwareKey.sign(VishingShield.revokeMessage(item.requestId, "COACHED")) ?: throw TouchqueException.hardwareKey())
        }
        try {
            api.signed("POST", "/device/approvals/${java.net.URLEncoder.encode(item.requestId, "UTF-8")}/${if (yes) "reconfirm" else "revoke"}", body)
        } catch (e: TouchqueException) {
            // 404/409/410: no longer provisional (already answered or expired); anything else is retried.
            if (e.code == "call_active" || e.status !in setOf(404, 409, 410)) throw e
        }
        SecondThought.remove(appContext, item.requestId)
        _due.value = null
        checkSecondThought()
    }

    /** Ask again later (it stays pending for up to 12 hours). */
    fun postponeReconfirmation() {
        _due.value = null
    }

    /** Approvals still waiting for "Was this you?" (due or not yet), oldest first. */
    fun pendingReconfirmations(): List<TouchqueReconfirmation> = if (isConfigured) SecondThought.all(appContext) else emptyList()

    private fun checkSecondThought() {
        if (!isConfigured || _due.value != null || _requests.value.isNotEmpty()) return
        val now = System.currentTimeMillis()
        _due.value = SecondThought.all(appContext).firstOrNull { SecondThought.isDue(it, now, CoachingSignals.isCallActive(), CoachingSignals.lastCallEndedAt()) }
    }

    // ── Offline codes ───────────────────────────────────────────────────────

    /**
     * One BiometricPrompt, then a fresh code every 30 seconds for as long as you
     * keep the generator. Throws `offline_not_ready` while there is no usable
     * offline key (Android 11 or older, the app not yet opened online since the
     * enrollment, or the key invalidated because the screen lock was removed).
     */
    suspend fun offlineCodeGenerator(activity: FragmentActivity): OfflineCodeGenerator {
        requireConfigured()
        val enrolled = _enrollment.value ?: throw TouchqueException.notEnrolled()
        val offline = OfflineConfig.parse(storage[Storage.Key.OFFLINE_CONFIG])
        if (!OfflineKey.exists || OfflineKey.isInvalidated) throw TouchqueException.offlineNotReady()
        if (!Biometrics.authenticate(activity, "Show your offline code", null)) throw TouchqueException.cancelled()
        val shared = OfflineKey.sharedSecret(offline.kem)
        val key = OfflineCrypto.deriveK(shared, enrolled.deviceId, offline.kid).also { shared.fill(0) }
        return OfflineCodeGenerator(key, enrolled.integrationId, enrolled.externalUsername)
    }

    /**
     * Opens a Touchque offline QR (scanned by your app) without any prompt. Throws
     * `offline_not_ready`, `offline_qr_invalid` (not a Touchque offline QR, malformed or
     * another version), `offline_keys_renewed` (made for keys this phone has since
     * renewed: open the app online once, then scan a new code) or `not_for_this_phone`
     * (for another phone or account; it may be fake).
     */
    fun openOfflineQR(text: String): TouchqueOfflineChallenge {
        requireConfigured()
        val enrolled = _enrollment.value ?: throw TouchqueException.notEnrolled()
        val offline = OfflineConfig.parse(storage[Storage.Key.OFFLINE_CONFIG])
        val secret = storage[Storage.Key.DEVICE_SECRET] ?: throw TouchqueException.notEnrolled()
        return OfflineCrypto.openChallenge(text, offline.kid, secret, enrolled.integrationId, enrolled.externalUsername)
    }

    /** The code to type on the other screen (after BiometricPrompt). pick: with number matching, the number the user chose. */
    suspend fun offlineQRCode(activity: FragmentActivity, challenge: TouchqueOfflineChallenge, pick: String? = null): String {
        val generator = offlineCodeGenerator(activity)
        val code = OfflineCrypto.code(generator.key, OfflineCrypto.codeMessage(challenge.id, generator.integrationId, challenge.type, challenge.nonce, challenge.expSeconds, challenge.details, pick))
        return OfflineCrypto.format(code)
    }

    /** The workspace logo Touchque sent at enrollment (when your theme sets none). */
    fun serverLogo(): android.graphics.Bitmap? = if (isConfigured) BrandLogo.load(appContext) else null

    // ── Socket events (main thread) ─────────────────────────────────────────

    private val socketListener = object : SocketListener {
        override fun onState(state: TouchqueConnectionState) {
            _connection.value = state
        }

        override fun onRequest(request: TouchqueRequest) {
            if (request.isExpired) return
            _onCall.value = CoachingSignals.snapshot().call == VishingShield.Call.ACTIVE
            val list = _requests.value
            if (list.any { it.id == request.id }) {
                _requests.value = list.map { if (it.id == request.id) request else it }
            } else {
                _requests.value = listOf(request) + list
                _due.value = null
                onRequest?.invoke(request)
            }
            scope.launch {
                delay(request.remainingMs() + 500)
                _requests.value = _requests.value.filterNot { it.id == request.id && it.isExpired }
            }
        }

        override fun onRequestUpdate(id: String, risk: TouchqueRequest.Risk?, mirror: TouchqueRequest.Mirror?) {
            _requests.value = _requests.value.map {
                if (it.id != id) it else it.copy(
                    risk = risk ?: it.risk,
                    // A phishing verdict is never taken back on this screen.
                    mirror = if (it.mirror?.isPhishing == true) it.mirror else (mirror ?: it.mirror),
                )
            }
        }

        override fun onApproved(id: String, provisional: Boolean) = finish(id, TouchqueOutcome.Approved(provisional))
        override fun onRejected(id: String) = finish(id, TouchqueOutcome.Rejected)
        override fun onRefused(message: String, code: String?, requestId: String?, terminal: Boolean?) {
            // terminal: false (or a retryable code) keeps the request: see TouchqueOutcome.isRetryable.
            if (requestId != null) finish(requestId, TouchqueOutcome.Refused(code, message, terminal))
        }
    }

    private fun enrollmentJson(e: TouchqueEnrollment) = JSONObject()
        .put("deviceId", e.deviceId).put("externalUsername", e.externalUsername).put("integrationId", e.integrationId)
        .put("companyName", e.companyName).put("brandColor", e.brandColor).put("hardwareKey", e.hardwareKey).put("attestation", e.attestation ?: "")
        .toString()

    private fun parseEnrollment(json: String) = runCatching {
        val o = JSONObject(json)
        TouchqueEnrollment(o.getString("deviceId"), o.getString("externalUsername"), o.getString("integrationId"), o.optString("companyName"),
            o.optString("brandColor", "#007AFF"), o.optBoolean("hardwareKey"), o.optString("attestation").takeIf { it.isNotEmpty() })
    }.getOrNull()

    /**
     * End-to-end tests on an emulator: simulates a call ("active" | "recent";
     * null ends it) for Vishing Shield. Only in a debuggable build of your app,
     * after [configure]; returns false and does nothing otherwise.
     */
    fun debugSimulateCall(state: String?): Boolean {
        if (!debugHooksAllowed(isConfigured, debuggable)) return false
        CoachingSignals.simulatedCall = state
        return true
    }

    /** The test hooks work only in a configured app that is debuggable (the flag configure() read). */
    internal fun debugHooksAllowed(configured: Boolean, debuggable: Boolean): Boolean = configured && debuggable

    /** android:debuggable of the app, from its ApplicationInfo flags. */
    internal fun isDebuggable(applicationFlags: Int): Boolean = (applicationFlags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
}

/** Time-based offline codes from a key derived once (see [Touchque.offlineCodeGenerator]). */
class OfflineCodeGenerator internal constructor(internal val key: ByteArray, internal val integrationId: String, private val externalUsername: String) {
    /** The code for now, on Touchque's clock when the phone has reached it since it restarted. */
    fun code(wallMs: Long = System.currentTimeMillis()): TouchqueOfflineCode {
        val (now, anchored) = TimeAnchor.now(wallMs)
        val step = now / 1000 / OfflineCrypto.STEP_SECONDS
        val code = OfflineCrypto.code(key, OfflineCrypto.totpMessage(integrationId, externalUsername, step, anchored))
        val offset = wallMs - now
        return TouchqueOfflineCode(code, (step + 1) * OfflineCrypto.STEP_SECONDS * 1000 + offset, anchored, if (anchored) offset else null)
    }
}

/** Approvals given during a call, waiting for "Was this you?" (not secret: id, title, brand). */
internal object SecondThought {
    const val REMINDER_MS = 600_000L
    private const val MAX_AGE_MS = 12 * 3600_000L
    private fun prefs(c: Context) = c.getSharedPreferences("touchque_sdk_second_thought", Context.MODE_PRIVATE)

    fun all(c: Context): List<TouchqueReconfirmation> {
        val arr = runCatching { JSONArray(prefs(c).getString("list", "[]")) }.getOrDefault(JSONArray())
        val now = System.currentTimeMillis()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            TouchqueReconfirmation(o.getString("id"), o.optString("title"), o.optString("company"), o.getLong("at"), o.optString("ctx").takeIf { it.isNotEmpty() })
        }.filter { now - it.approvedAtMs < MAX_AGE_MS }.sortedBy { it.approvedAtMs }
    }

    fun add(c: Context, item: TouchqueReconfirmation) = save(c, all(c).filterNot { it.requestId == item.requestId } + item)
    fun remove(c: Context, id: String) = save(c, all(c).filterNot { it.requestId == id })
    fun clear(c: Context) = prefs(c).edit().clear().apply()

    fun isDue(item: TouchqueReconfirmation, now: Long, callActive: Boolean, lastCallEndedAt: Long?): Boolean {
        if (callActive) return false
        if (now - item.approvedAtMs >= REMINDER_MS) return true
        return lastCallEndedAt != null && lastCallEndedAt >= item.approvedAtMs
    }

    private fun save(c: Context, list: List<TouchqueReconfirmation>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.requestId).put("title", it.title).put("company", it.companyName).put("at", it.approvedAtMs).put("ctx", it.context ?: "")) }
        prefs(c).edit().putString("list", arr.toString()).apply()
    }
}

/** The workspace logo sent at enrollment, in the app's private files. */
internal object BrandLogo {
    private fun file(c: Context) = java.io.File(c.filesDir, "touchque_sdk_logo")

    fun save(c: Context, dataUrl: String) {
        val data = B64.decode(dataUrl.substringAfter(",")) ?: return
        runCatching { file(c).writeBytes(data) }
    }

    fun load(c: Context): android.graphics.Bitmap? = runCatching {
        val f = file(c)
        if (f.exists()) android.graphics.BitmapFactory.decodeFile(f.path) else null
    }.getOrNull()

    fun clear(c: Context) {
        runCatching { file(c).delete() }
    }
}
