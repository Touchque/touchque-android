package com.touchque.sdk

/**
 * A request your user is asked to approve: a sign-in, a protected action (a
 * new delivery address, a payment, sharing a record, moving miles…), an AI
 * agent's request or a recovery notice. Everything on it was rendered by the
 * Touchque server from what your backend sent; the approval signs the details
 * exactly as shown.
 */
data class TouchqueRequest(
    val id: String,
    /** The action type key ("LOGIN", "CHANGE_ADDRESS", …). */
    val type: String,
    /** The action type's display name, e.g. "Change delivery address". */
    val title: String,
    val summary: String,
    /** The workspace marked this action type critical. */
    val critical: Boolean,
    val externalUsername: String,
    val integrationId: String,
    val companyName: String,
    /** The workspace's brand color (hex), used when your theme sets none. */
    val brandColor: String,
    val referenceId: String?,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val details: List<Detail>,
    val origin: Origin,
    /** Number matching: how many digits the user types from the screen that asked (the number never reaches the phone). */
    val numberDigits: Int?,
    val risk: Risk?,
    val mirror: Mirror?,
    val codeReply: CodeReply?,
    /** Vishing Shield: the server wants the phone's call / screen-share context with the approval. */
    val callAware: Boolean,
    /**
     * Second Thought questions of this action type (at most two, in its
     * language): each needs a yes or no before Approve. The answers are signed
     * with the approval; a risky one makes the approval provisional.
     */
    val questions: List<Question> = emptyList(),
) {
    data class Detail(val label: String, val value: String)

    /** A yes/no question asked before Approve (Second Thought). */
    data class Question(val id: String, val text: String)

    /** What the server noticed (never the score). level: "none" | "elevated" | "high". */
    data class Risk(val level: String, val reasons: List<String>) {
        val isHigh: Boolean get() = level == "high"
        val isVisible: Boolean get() = level != "none" || reasons.isNotEmpty()
    }

    /** Mirror Alarm: the page that asked is not the real site. Approving is impossible. */
    data class Mirror(val verdict: String, val host: String?) {
        val isPhishing: Boolean get() = verdict == "proxy"
    }

    /** The user types back a code they received; it is encrypted on the phone to the requester's key. */
    class CodeReply(val channel: String?, val target: String?, val minLength: Int, val maxLength: Int, internal val key: ByteArray) {
        val numeric: Boolean get() = channel in setOf("sms", "whatsapp", "app")
    }

    data class Origin(val location: String?, val ip: String?, val browser: String?, val os: String?, val deviceType: String?) {
        val summary: String? get() = listOfNotNull(browser, os).takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    val asksNumber: Boolean get() = (numberDigits ?: 0) > 0
    val lifetimeMs: Long get() = maxOf(1000, expiresAtMs - createdAtMs)
    fun remainingMs(now: Long = System.currentTimeMillis()): Long = maxOf(0, expiresAtMs - now)
    val isExpired: Boolean get() = remainingMs() <= 0
}

/**
 * [CONNECTED] means the end-to-end encrypted channel is up (the key exchange completed),
 * not only the socket: until then the state stays [CONNECTING] (or [RECONNECTING]).
 */
enum class TouchqueConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

/** How a decision ended. */
sealed class TouchqueOutcome {
    /** provisional: given during a call, so the server holds risky follow-ups until "Was this you?" is answered. */
    data class Approved(val provisional: Boolean) : TouchqueOutcome()
    object Rejected : TouchqueOutcome()

    /**
     * Touchque refused it, or no answer came: [code] says why (CHALLENGE_MISMATCH,
     * REQUEST_EXPIRED, PASSKEY_STEP_UP_ON_CALL, VISHING_SUSPECTED, PHISHING_ORIGIN…;
     * NOT_CONNECTED and TIMEOUT come from the SDK itself). [message] is the server's
     * developer text: show your own words ([isRetryable] tells which kind it is).
     * [terminal] is the server's own flag when it sent one: false means it keeps the
     * request open.
     */
    data class Refused(val code: String?, val message: String, val terminal: Boolean? = null) : TouchqueOutcome()

    /**
     * Nothing was decided: the user can simply try again. The request stays in
     * [Touchque.requests] until it is answered or expires. True for a refusal whose
     * code is one of [RETRYABLE_CODES] (no secure connection yet, no answer in time,
     * a check the server wants done once more, a server error that left the request
     * open) and for any refusal the server marked `terminal: false`.
     */
    val isRetryable: Boolean
        get() = this is Refused && ((code != null && code in RETRYABLE_CODES) || terminal == false)
}

/**
 * The refusals that leave the request open (the same set on iOS), in order: the
 * user tries again. The server sends none of them as final.
 */
internal val RETRYABLE_CODES: Set<String> = setOf(
    "APPROVAL_TOKEN_REQUIRED", "APPROVE_FAILED", "BIOMETRIC_ATTESTATION_EXPIRED", "BIOMETRIC_ATTESTATION_REQUIRED",
    "CHALLENGE_REQUIRED", "DEVICE_SECRET_UNAVAILABLE", "HARDWARE_SIGNATURE_REQUIRED", "NOT_AUTHENTICATED",
    "NOT_CONNECTED", "RISK_ENGINE_UNAVAILABLE", "TIMEOUT",
)

/** Why the user said no. */
enum class TouchqueRejectReason(internal val wire: String?) {
    DECLINE(null),
    /** "This wasn't me": approvals freeze and your backend is told. */
    NOT_ME("NOT_ME"),
    /** "Someone on the phone told me to approve": frozen and reported as a scam attempt. */
    COACHED("COACHED"),
}

/** The user this app approves for. */
data class TouchqueEnrollment(
    val deviceId: String,
    val externalUsername: String,
    val integrationId: String,
    val companyName: String,
    val brandColor: String,
    /** Approvals are signed by an Android Keystore key. */
    val hardwareKey: Boolean,
    /** "android-key" when the app and its key were proven at enrollment. */
    val attestation: String?,
)

/** An approval given during a call, waiting for "Was this you?". */
data class TouchqueReconfirmation(
    val requestId: String,
    val title: String,
    val companyName: String,
    val approvedAtMs: Long,
    val context: String?,
) {
    /** "call", "screen", "remote" or "answers" (an answer to a Second Thought question). */
    val situation: String
        get() {
            val c = context.orEmpty()
            return when {
                c == "answers" -> "answers"
                c.contains("call=active") || c.contains("call=recent") || c.isEmpty() -> "call"
                c.contains("capture=1") -> "screen"
                c.contains("remote=1") -> "remote"
                else -> "call"
            }
        }
}

/** A time-based offline code. */
data class TouchqueOfflineCode(val code: String, val validUntilMs: Long, val anchored: Boolean, val clockSkewMs: Long?) {
    val formatted: String get() = if (code.length == 7) "${code.take(3)}-${code.takeLast(4)}" else code
}

/** A Touchque offline QR (TQ2) opened on this phone. */
data class TouchqueOfflineChallenge(
    val id: String,
    val companyName: String,
    val externalUsername: String,
    val type: String,
    val title: String,
    val critical: Boolean,
    val details: List<TouchqueRequest.Detail>,
    val location: String?,
    val device: String?,
    val ip: String?,
    val expiresAtMs: Long,
    /** Number matching: pick the number shown under the QR. */
    val numberChoices: List<String>?,
    internal val nonce: String,
    internal val expSeconds: Long,
)

/**
 * Why Touchque refused a feature for the organization behind this app (HTTP 403,
 * `{ "error", "feature": "mobile_sdk", "message" }`). The SDK's own calls only get
 * [OFF], while the Mobile SDK is switched off on Touchque. [NOT_IN_PLAN] and
 * [READ_ONLY] come from your backend's calls (`POST /mobile/enrollments`,
 * `PUT /mobile/settings`…); [of] reads them too, for example from your backend's
 * answer.
 */
enum class TouchqueFeatureRefusal(val code: String) {
    /** `feature_not_in_plan`: not in the organization's plan; an owner or admin adds it in the Touchque dashboard. */
    NOT_IN_PLAN("feature_not_in_plan"),
    /** `feature_read_only`: being turned off; for 14 days reads still work and changes (such as new enrollment tokens) are refused. */
    READ_ONLY("feature_read_only"),
    /** `feature_off`: switched off on Touchque. */
    OFF("feature_off");

    companion object {
        fun of(code: String?): TouchqueFeatureRefusal? = values().firstOrNull { it.code == code }
    }
}

/**
 * `code` is a stable, machine-readable code: one of the SDK's own
 * (`insecure_base_url`, `not_enrolled`, `authentication_cancelled`,
 * `offline_not_ready`, `tls_pin_mismatch`, `network`… listed in the README) or
 * Touchque's. `featureRefusal` is set when the organization cannot use the feature
 * here (`feature`: its catalog id, `mobile_sdk` for this SDK's calls); the
 * enrollment on this phone stays.
 */
class TouchqueException(val code: String, message: String, val status: Int? = null, val feature: String? = null) : Exception(message) {
    /** Not in the plan, being turned off, or switched off on Touchque; null for other errors. */
    val featureRefusal: TouchqueFeatureRefusal? get() = TouchqueFeatureRefusal.of(code)

    companion object {
        internal fun notEnrolled() = TouchqueException("not_enrolled", "This app is not enrolled as an approver yet.")
        internal fun cancelled() = TouchqueException("authentication_cancelled", "Authentication was cancelled.")
        internal fun hardwareKey() = TouchqueException("hardware_key_unavailable", "The secure hardware key could not sign. Try again.")

        /** No usable offline key: Android 11 or older, the key is not made or registered yet, or it was invalidated. */
        internal fun offlineNotReady() = TouchqueException(
            "offline_not_ready", "Offline codes are not ready on this phone. They need Android 12 or later and the app opened once with an internet connection.",
        )

        /** The QR was sealed for another phone or account (or altered). */
        internal fun notForThisPhone() = TouchqueException("not_for_this_phone", "This code is not for this phone. It may be fake: do not approve.")

        /** Not a Touchque offline QR, malformed, or a version this SDK does not read. */
        internal fun offlineQrInvalid() = TouchqueException("offline_qr_invalid", "This is not a Touchque offline code this app can read.")

        /** The QR names security keys this phone does not hold (renewed since, or not synced yet). */
        internal fun offlineKeysRenewed() = TouchqueException(
            "offline_keys_renewed", "Security keys were renewed. Open the app once with an internet connection, then scan a new code.",
        )
    }
}
