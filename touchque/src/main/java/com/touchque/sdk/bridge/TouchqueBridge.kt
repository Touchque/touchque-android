package com.touchque.sdk.bridge

import android.app.Activity
import android.content.Context
import android.graphics.BitmapFactory
import android.view.ViewGroup
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.fragment.app.FragmentActivity
import com.touchque.sdk.OfflineCodeGenerator
import com.touchque.sdk.Touchque
import com.touchque.sdk.TouchqueEnrollment
import com.touchque.sdk.TouchqueException
import com.touchque.sdk.TouchqueOfflineChallenge
import com.touchque.sdk.TouchqueOfflineCode
import com.touchque.sdk.TouchqueOutcome
import com.touchque.sdk.TouchqueReconfirmation
import com.touchque.sdk.TouchqueRejectReason
import com.touchque.sdk.TouchqueRequest
import com.touchque.sdk.internal.B64
import com.touchque.sdk.ui.TouchqueApprovalHost
import com.touchque.sdk.ui.TouchqueOfflineCodeScreen
import com.touchque.sdk.ui.TouchqueStrings
import com.touchque.sdk.ui.TouchqueTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * A failed call: [code] is stable ("authentication_cancelled", "not_enrolled",
 * "insecure_base_url", "offline_not_ready", "not_for_this_phone", "offline_qr_invalid",
 * "offline_keys_renewed", "tls_pin_mismatch", a server code…).
 */
class TouchqueBridgeException(val code: String, message: String) : Exception(message)

/**
 * One string-keyed API over Touchque and its Compose screens for
 * cross-platform wrappers (React Native, Flutter, …). Arguments and results
 * are maps, lists, strings, numbers, booleans and null; dates are
 * milliseconds since 1970. A wrapper only moves messages: [call] in, [emit] out.
 *
 * Events: "state" (a full snapshot, after any change), "request" (a new
 * request), "outcome" ({ requestId, outcome }), "unenrolled" ({ reason }).
 */
object TouchqueBridge {
    /** Set by the wrapper: forwards an event to JavaScript / Dart (main thread). */
    var emit: ((String, Map<String, Any?>) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var configuredWith: String? = null
    private var stateJob: Job? = null
    private var activity: WeakReference<Activity>? = null
    private var overlay: WeakReference<ComposeView>? = null
    private val generators = mutableMapOf<String, OfflineCodeGenerator>()
    private val challenges = mutableMapOf<String, TouchqueOfflineChallenge>()

    private var approvalsTheme by mutableStateOf<TouchqueTheme?>(null)
    private var offlineTheme by mutableStateOf<TouchqueTheme?>(null)

    /**
     * The wrapper's current activity (null when it goes away). Approvals need a
     * FragmentActivity for BiometricPrompt: React Native's ReactActivity is one;
     * in Flutter use FlutterFragmentActivity.
     */
    fun setActivity(current: Activity?) {
        activity = current?.let { WeakReference(it) }
        overlay = null
        if (current != null && (approvalsTheme != null || offlineTheme != null)) attachOverlay(current)
    }

    suspend fun call(context: Context, method: String, args: Map<String, Any?> = emptyMap()): Any? = withContext(Dispatchers.Main.immediate) {
        try {
            dispatch(context, method, args)
        } catch (e: TouchqueException) {
            throw bridgeError(e)
        } catch (e: IllegalStateException) {
            throw bridgeError(e)
        }
    }

    /**
     * What a wrapper receives for a failure: a [TouchqueException] keeps its code
     * (insecure_base_url, the offline codes, tls_pin_mismatch, feature_off, a server
     * code…); configure() not called yet is not_configured.
     */
    internal fun bridgeError(e: Exception): TouchqueBridgeException = when (e) {
        is TouchqueBridgeException -> e
        is TouchqueException -> TouchqueBridgeException(e.code, e.message ?: "Touchque failed.")
        else -> TouchqueBridgeException("not_configured", e.message ?: "Touchque is not configured.")
    }

    private suspend fun dispatch(context: Context, method: String, args: Map<String, Any?>): Any? = when (method) {
        "configure" -> {
            configure(context, args)
            state()
        }
        "state" -> state()
        "enroll" -> encode(Touchque.enroll(string(args, "token")))
        "unenroll" -> Touchque.unenroll().let { null }
        "refreshEnrollment" -> {
            Touchque.refreshEnrollment()
            Touchque.enrollment.value?.let(::encode)
        }
        "setPushToken" -> Touchque.setPushToken(string(args, "token")).let { null }
        "handlePush" -> Touchque.handlePush(pushData(args["data"]))
        "isTouchquePush" -> Touchque.isTouchquePush(pushData(args["data"]))
        "connect" -> Touchque.connect().let { null }
        "disconnect" -> Touchque.disconnect().let { null }
        "approve" -> {
            val request = pending(args)
            @Suppress("UNCHECKED_CAST")
            val answers = (args["answers"] as? Map<String, Any?>).orEmpty().mapNotNull { (k, v) -> (v as? Boolean)?.let { k to it } }.toMap()
            encode(Touchque.approve(fragmentActivity(), request, text(args["number"]), text(args["code"]), answers))
        }
        "reject" -> {
            val request = pending(args)
            encode(Touchque.reject(request, rejectReason(args["reason"])))
        }
        "reconfirm" -> {
            val id = string(args, "requestId")
            val item = Touchque.pendingReconfirmations().firstOrNull { it.requestId == id }
                ?: throw TouchqueBridgeException("reconfirmation_not_found", "Nothing to confirm for this request any more.")
            Touchque.reconfirm(fragmentActivity(), item, args["yes"] == true)
            null
        }
        "postponeReconfirmation" -> Touchque.postponeReconfirmation().let { null }
        "offlineCode" -> encode(Touchque.offlineCodeGenerator(fragmentActivity()).code())
        "startOfflineCodes" -> {
            val generator = Touchque.offlineCodeGenerator(fragmentActivity())
            val handle = UUID.randomUUID().toString()
            generators[handle] = generator
            mapOf("handle" to handle, "code" to encode(generator.code()))
        }
        "nextOfflineCode" -> encode(
            generators[string(args, "handle")]?.code() ?: throw TouchqueBridgeException("offline_codes_stopped", "Show the offline code again."),
        )
        "stopOfflineCodes" -> generators.remove(string(args, "handle")).let { null }
        "openOfflineQR" -> {
            val challenge = Touchque.openOfflineQR(string(args, "text"))
            challenges[challenge.id] = challenge
            encode(challenge)
        }
        "offlineQRCode" -> {
            val challenge = challenges[string(args, "challengeId")] ?: throw TouchqueBridgeException("challenge_not_found", "Scan the code again.")
            Touchque.offlineQRCode(fragmentActivity(), challenge, text(args["pick"]))
        }
        "presentApprovals" -> {
            approvalsTheme = theme(context, map(args["theme"]))
            currentActivity()?.let(::attachOverlay)
            null
        }
        "dismissApprovals" -> {
            approvalsTheme = null
            null
        }
        "showOfflineCode" -> {
            offlineTheme = theme(context, map(args["theme"]))
            currentActivity()?.let(::attachOverlay)
            null
        }
        // For end-to-end tests on an emulator: "active" | "recent" | null. False (ignored) unless the app is debuggable.
        "simulateCall" -> Touchque.debugSimulateCall(text(args["state"]))
        else -> throw TouchqueBridgeException("unknown_method", "Touchque has no method \"$method\".")
    }

    // ── Setup and state ─────────────────────────────────────────────────────

    private fun configure(context: Context, args: Map<String, Any?>) {
        val signature = JSONObject(args.toSortedMap() as Map<*, *>).toString()
        if (signature == configuredWith && Touchque.isConfigured) return // a JavaScript reload calls it again
        val template = text(args["promptTitle"])
        val defaults = Touchque.Config()
        Touchque.configure(
            context,
            Touchque.Config(
                baseUrl = text(args["baseUrl"]) ?: defaults.baseUrl,
                promptTitle = if (template != null) { r -> fill(template, r) } else defaults.promptTitle,
                connectInForeground = args["connectInForeground"] as? Boolean ?: defaults.connectInForeground,
            ),
        )
        configuredWith = signature // only once accepted: a refused baseUrl is refused again on the next call
        Touchque.onRequest = { emit?.invoke("request", mapOf("request" to encode(it))) }
        Touchque.onOutcome = { id, outcome -> emit?.invoke("outcome", mapOf("requestId" to id, "outcome" to encode(outcome))) }
        Touchque.onUnenrolled = { emit?.invoke("unenrolled", mapOf("reason" to it)) }
        stateJob?.cancel()
        val flows: List<Flow<Any?>> = listOf(
            Touchque.enrollment, Touchque.requests, Touchque.connectionState, Touchque.dueReconfirmation, Touchque.onCall, Touchque.keysLost,
        )
        stateJob = scope.launch { combine(flows) { }.collect { emit?.invoke("state", state()) } }
    }

    fun state(): Map<String, Any?> = mapOf(
        "platform" to "android",
        "version" to Touchque.VERSION,
        "enrollment" to Touchque.enrollment.value?.let(::encode),
        "requests" to Touchque.requests.value.map(::encode),
        "connectionState" to Touchque.connectionState.value.name.lowercase(),
        "dueReconfirmation" to Touchque.dueReconfirmation.value?.let(::encode),
        "pendingReconfirmations" to (if (Touchque.isConfigured) Touchque.pendingReconfirmations() else emptyList()).map(::encode),
        "onCall" to Touchque.onCall.value,
        "screenShared" to false,
        "keysLost" to Touchque.keysLost.value,
    )

    private fun pending(args: Map<String, Any?>): TouchqueRequest {
        val id = string(args, "requestId")
        return Touchque.requests.value.firstOrNull { it.id == id }
            ?: throw TouchqueBridgeException("request_not_found", "This request is no longer waiting (answered or expired).")
    }

    private fun currentActivity(): Activity? = activity?.get()

    private fun fragmentActivity(): FragmentActivity = currentActivity() as? FragmentActivity
        ?: throw TouchqueBridgeException(
            "no_activity",
            "Approvals need the app's activity to be a FragmentActivity (Flutter: FlutterFragmentActivity; React Native's ReactActivity already is one).",
        )

    // ── Drop-in screens over a React Native / Flutter app ──────────────────

    /** An empty Compose view on the activity: the approval screens are dialogs (their own windows). */
    private fun attachOverlay(activity: Activity) {
        if (overlay?.get()?.isAttachedToWindow == true) return
        val view = ComposeView(activity).apply { setContent { Overlay() } }
        activity.addContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        overlay = WeakReference(view)
    }

    @Composable
    private fun Overlay() {
        approvalsTheme?.let { TouchqueApprovalHost(it) {} }
        offlineTheme?.let { t ->
            Dialog(onDismissRequest = { offlineTheme = null }) {
                Surface(color = t.background, shape = androidx.compose.foundation.shape.RoundedCornerShape(t.cornerRadius), modifier = Modifier.fillMaxWidth()) {
                    TouchqueOfflineCodeScreen(t)
                }
            }
        }
    }

    // ── Encoding ────────────────────────────────────────────────────────────

    fun encode(r: TouchqueRequest): Map<String, Any?> = mapOf(
        "id" to r.id, "type" to r.type, "title" to r.title, "summary" to r.summary, "critical" to r.critical,
        "externalUsername" to r.externalUsername, "integrationId" to r.integrationId, "companyName" to r.companyName,
        "brandColor" to r.brandColor, "referenceId" to r.referenceId, "createdAt" to r.createdAtMs, "expiresAt" to r.expiresAtMs,
        "details" to r.details.map { mapOf("label" to it.label, "value" to it.value) },
        "origin" to mapOf(
            "location" to r.origin.location, "ip" to r.origin.ip, "browser" to r.origin.browser, "os" to r.origin.os,
            "deviceType" to r.origin.deviceType, "summary" to r.origin.summary,
        ),
        "numberDigits" to r.numberDigits,
        "risk" to r.risk?.let { mapOf("level" to it.level, "reasons" to it.reasons) },
        "mirror" to r.mirror?.let { mapOf("verdict" to it.verdict, "host" to it.host, "isPhishing" to it.isPhishing) },
        "codeReply" to r.codeReply?.let {
            mapOf("channel" to it.channel, "target" to it.target, "minLength" to it.minLength, "maxLength" to it.maxLength, "numeric" to it.numeric)
        },
        "callAware" to r.callAware,
        "questions" to r.questions.map { mapOf("id" to it.id, "text" to it.text) },
    )

    fun encode(e: TouchqueEnrollment): Map<String, Any?> = mapOf(
        "deviceId" to e.deviceId, "externalUsername" to e.externalUsername, "integrationId" to e.integrationId,
        "companyName" to e.companyName, "brandColor" to e.brandColor, "hardwareKey" to e.hardwareKey, "attestation" to e.attestation,
    )

    /** A refusal says whether the request stays open for another try ("retryable", TouchqueOutcome.isRetryable). */
    fun encode(o: TouchqueOutcome): Map<String, Any?> = when (o) {
        is TouchqueOutcome.Approved -> mapOf("status" to "approved", "provisional" to o.provisional)
        TouchqueOutcome.Rejected -> mapOf("status" to "rejected")
        is TouchqueOutcome.Refused -> mapOf("status" to "refused", "code" to o.code, "message" to o.message, "retryable" to o.isRetryable)
    }

    fun encode(r: TouchqueReconfirmation): Map<String, Any?> = mapOf(
        "requestId" to r.requestId, "title" to r.title, "companyName" to r.companyName, "approvedAt" to r.approvedAtMs,
        "context" to r.context, "situation" to r.situation,
    )

    fun encode(c: TouchqueOfflineCode): Map<String, Any?> = mapOf(
        "code" to c.code, "formatted" to c.formatted, "validUntil" to c.validUntilMs, "anchored" to c.anchored, "clockSkewMs" to c.clockSkewMs,
    )

    fun encode(c: TouchqueOfflineChallenge): Map<String, Any?> = mapOf(
        "id" to c.id, "companyName" to c.companyName, "externalUsername" to c.externalUsername, "type" to c.type, "title" to c.title,
        "critical" to c.critical, "details" to c.details.map { mapOf("label" to it.label, "value" to it.value) },
        "location" to c.location, "device" to c.device, "ip" to c.ip, "expiresAt" to c.expiresAtMs, "numberChoices" to c.numberChoices,
    )

    // ── Theme ───────────────────────────────────────────────────────────────

    /**
     * A theme from plain values: colors "#RRGGBB" / "#RRGGBBAA", cornerRadius,
     * displayName, logo (a data: URL, a file path or file: URL) and strings (any
     * text by name; "%s" placeholders; maps such as riskReasons are merged).
     */
    fun theme(context: Context?, d: Map<String, Any?>): TouchqueTheme {
        val base = TouchqueTheme()
        return base.copy(
            accent = color(d["accent"]) ?: base.accent,
            onAccent = color(d["onAccent"]) ?: base.onAccent,
            background = color(d["background"]) ?: base.background,
            surface = color(d["surface"]) ?: base.surface,
            text = color(d["text"]) ?: base.text,
            secondaryText = color(d["secondaryText"]) ?: base.secondaryText,
            danger = color(d["danger"]) ?: base.danger,
            warning = color(d["warning"]) ?: base.warning,
            success = color(d["success"]) ?: base.success,
            cornerRadius = (d["cornerRadius"] as? Number)?.toFloat()?.dp ?: base.cornerRadius,
            logo = context?.let { logo(it, d["logo"]) } ?: base.logo,
            displayName = text(d["displayName"]) ?: base.displayName,
            strings = strings(map(d["strings"])),
        )
    }

    fun strings(d: Map<String, Any?>): TouchqueStrings = d.entries.fold(TouchqueStrings()) { s, (key, value) ->
        val v = (value as? String)?.replace("%@", "%s")
        @Suppress("UNCHECKED_CAST")
        val m = (value as? Map<String, Any?>)?.mapNotNull { (k, item) -> (item as? String)?.let { k to it } }?.toMap()
        when {
            m != null -> when (key) {
                "codeFrom" -> s.copy(codeFrom = s.codeFrom + m)
                "riskReasons" -> s.copy(riskReasons = s.riskReasons + m)
                "refused" -> s.copy(refused = s.refused + m)
                "reconfirmSituation" -> s.copy(reconfirmSituation = s.reconfirmSituation + m)
                else -> s
            }
            v == null -> s
            else -> when (key) {
                "asking" -> s.copy(asking = v)
                "approve" -> s.copy(approve = v)
                "deny" -> s.copy(deny = v)
                "notMe" -> s.copy(notMe = v)
                "coached" -> s.copy(coached = v)
                "typeNumber" -> s.copy(typeNumber = v)
                "typeCode" -> s.copy(typeCode = v)
                "expired" -> s.copy(expired = v)
                "from" -> s.copy(from = v)
                "critical" -> s.copy(critical = v)
                "onCallTitle" -> s.copy(onCallTitle = v)
                "onCallBody" -> s.copy(onCallBody = v)
                "phishingTitle" -> s.copy(phishingTitle = v)
                "phishingBody" -> s.copy(phishingBody = v)
                "riskTitle" -> s.copy(riskTitle = v)
                "approved" -> s.copy(approved = v)
                "approvedProvisional" -> s.copy(approvedProvisional = v)
                "yes" -> s.copy(yes = v)
                "no" -> s.copy(no = v)
                "denied" -> s.copy(denied = v)
                "reported" -> s.copy(reported = v)
                "tryAgain" -> s.copy(tryAgain = v)
                "close" -> s.copy(close = v)
                "reconfirmTitle" -> s.copy(reconfirmTitle = v)
                "reconfirmBody" -> s.copy(reconfirmBody = v)
                "reconfirmYes" -> s.copy(reconfirmYes = v)
                "reconfirmNo" -> s.copy(reconfirmNo = v)
                "reconfirmLater" -> s.copy(reconfirmLater = v)
                "reconfirmDoneYes" -> s.copy(reconfirmDoneYes = v)
                "reconfirmDoneNo" -> s.copy(reconfirmDoneNo = v)
                "offlineTitle" -> s.copy(offlineTitle = v)
                "offlineBody" -> s.copy(offlineBody = v)
                "offlineShow" -> s.copy(offlineShow = v)
                "offlineClockOff" -> s.copy(offlineClockOff = v)
                "securedBy" -> s.copy(securedBy = v)
                else -> s // iOS-only texts (expiresIn, screenShared…) and unknown keys
            }
        }
    }

    fun color(value: Any?): Color? {
        val s = text(value)?.trim()?.removePrefix("#") ?: return null
        if (s.length != 6 && s.length != 8) return null
        val v = s.toLongOrNull(16) ?: return null
        val rgba = if (s.length == 6) (v shl 8) or 0xFF else v
        return Color(
            red = ((rgba shr 24) and 0xFF).toInt(), green = ((rgba shr 16) and 0xFF).toInt(),
            blue = ((rgba shr 8) and 0xFF).toInt(), alpha = (rgba and 0xFF).toInt(),
        )
    }

    private fun logo(context: Context, value: Any?): BitmapPainter? {
        val s = text(value) ?: return null
        val bitmap = runCatching {
            if (s.startsWith("data:")) B64.decode(s.substringAfter(","))?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            else BitmapFactory.decodeFile(File(s.removePrefix("file://")).path)
        }.getOrNull() ?: return null
        return BitmapPainter(bitmap.asImageBitmap())
    }

    // ── Small helpers ───────────────────────────────────────────────────────

    internal fun fill(template: String, r: TouchqueRequest) = template.replace("{title}", r.title).replace("{company}", r.companyName)

    fun rejectReason(value: Any?): TouchqueRejectReason = when (text(value) ?: "decline") {
        "decline" -> TouchqueRejectReason.DECLINE
        "not_me" -> TouchqueRejectReason.NOT_ME
        "coached" -> TouchqueRejectReason.COACHED
        else -> throw TouchqueBridgeException("invalid_argument", "Unknown reject reason \"$value\".")
    }

    /** FCM data is string to string; a "touchque" object becomes its JSON text. */
    internal fun pushData(value: Any?): Map<String, String> = map(value).mapNotNull { (k, v) ->
        when (v) {
            null -> null
            is String -> k to v
            is Map<*, *> -> k to JSONObject(v).toString()
            is List<*> -> k to JSONArray(v).toString()
            else -> k to v.toString()
        }
    }.toMap()

    private fun string(args: Map<String, Any?>, key: String): String =
        text(args[key]) ?: throw TouchqueBridgeException("invalid_argument", "$key is required.")

    private fun text(value: Any?): String? = (value as? String)?.takeIf { it.isNotEmpty() }

    @Suppress("UNCHECKED_CAST")
    private fun map(value: Any?): Map<String, Any?> = (value as? Map<String, Any?>).orEmpty()
}
