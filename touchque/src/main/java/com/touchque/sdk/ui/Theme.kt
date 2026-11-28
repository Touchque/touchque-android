package com.touchque.sdk.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Your brand on Touchque's approval screens: colors, shape, logo and every text. */
data class TouchqueTheme(
    /** Buttons, focus, countdown. Default: the workspace's brand color from Touchque. */
    val accent: Color? = null,
    val onAccent: Color = Color.White,
    val background: Color = Color(0xFFFFFFFF),
    val surface: Color = Color(0xFFF2F3F5),
    val text: Color = Color(0xFF15181C),
    val secondaryText: Color = Color(0xFF6B7280),
    val danger: Color = Color(0xFFD62828),
    val warning: Color = Color(0xFFDB8500),
    val success: Color = Color(0xFF21994F),
    val cornerRadius: Dp = 14.dp,
    /** Your logo; default: the workspace logo Touchque sent at enrollment, then the initial. */
    val logo: Painter? = null,
    /** Your name as the user knows it; default: the workspace's company name. */
    val displayName: String? = null,
    val strings: TouchqueStrings = TouchqueStrings(),
) {
    internal fun accentFor(hex: String?): Color = accent ?: parse(hex) ?: Color(0xFF007AFF)

    private fun parse(hex: String?): Color? {
        val s = hex?.trim()?.removePrefix("#") ?: return null
        if (s.length != 6) return null
        return s.toLongOrNull(16)?.let { Color(0xFF000000 or it) }
    }
}

/** Every text on the approval screens (English by default). %s placeholders in order. */
data class TouchqueStrings(
    val asking: String = "%s is asking you to approve",
    val approve: String = "Approve",
    val deny: String = "Deny",
    val notMe: String = "This wasn't me",
    val coached: String = "Someone on the phone told me to approve",
    val typeNumber: String = "Type the number shown on your other screen",
    val typeCode: String = "Type the code you received",
    val codeFrom: Map<String, String> = mapOf(
        "sms" to "Code from the SMS", "whatsapp" to "Code from WhatsApp", "email" to "Code from the e-mail",
        "app" to "Code from your authenticator app", "backup" to "One of your backup codes",
    ),
    val expired: String = "This request expired",
    val from: String = "From",
    val critical: String = "Important action",
    val onCallTitle: String = "You are on a call",
    val onCallBody: String = "We never ask you to approve during a call. If someone on the phone asked you to approve, hang up and tap \"Someone on the phone told me to approve\".",
    val phishingTitle: String = "This request came from a fake site",
    val phishingBody: String = "The page that asked is not the real site (%s). Do not approve. Close it and go to the site yourself.",
    val riskTitle: String = "Check this request carefully",
    val riskReasons: Map<String, String> = mapOf(
        "anonymizer_tor" to "It comes from a network that hides who is connecting (e.g. Tor)",
        "device_compromised" to "A security problem was seen on this phone",
        "recent_fraud_report" to "A suspicious request was recently reported on this account",
        "hosting_provider" to "It comes from a server or VPN address",
        "unusual_travel" to "The location is unusually far from the last one",
        "location_unverified" to "The location could not be verified",
        "new_country" to "First request from this country",
        "phishing_site" to "It may come from a fake site",
        "call_active" to "It arrived during a phone call",
    ),
    val approved: String = "Approved",
    val approvedProvisional: String = "Approved for now. We will ask you once more in a little while to be sure it was you.",
    val yes: String = "Yes",
    val no: String = "No",
    val denied: String = "Denied",
    val reported: String = "Reported. Your approvals are paused and %s has been told.",
    /**
     * What a refusal means for the user, by Touchque's code: the final ones on the
     * result screen, the retryable ones (TouchqueOutcome.isRetryable) next to the
     * buttons while the request stays open. A retryable code without a text of its
     * own shows APPROVE_FAILED's; a final one, the server's message.
     */
    val refused: Map<String, String> = mapOf(
        "CHALLENGE_MISMATCH" to "The number did not match. The request was stopped.",
        "PASSKEY_STEP_UP_ON_CALL" to "This request was started during a call. Continue on your computer with a passkey.",
        "VISHING_SUSPECTED" to "This looks like a scam call. The request was stopped.",
        "PHISHING_ORIGIN" to "This request came from a fake site. It was stopped.",
        "REQUEST_EXPIRED" to "This request expired.",
        "REQUEST_ALREADY_HANDLED" to "This request was already answered.",
        "DEVICE_INTEGRITY_FAILED" to "This phone failed its security check and can't approve important actions.",
        // Retryable: nothing was decided.
        "APPROVAL_TOKEN_REQUIRED" to "The request is still loading on this phone. Try again in a moment.",
        "APPROVE_FAILED" to "The approval didn't go through. Try again.",
        "BIOMETRIC_ATTESTATION_EXPIRED" to "Your phone's clock looks wrong. Set the date and time to automatic, then try again.",
        "BIOMETRIC_ATTESTATION_REQUIRED" to "Your confirmation didn't arrive. Try again.",
        "CHALLENGE_REQUIRED" to "Type the number shown on your other screen, then try again.",
        "DEVICE_SECRET_UNAVAILABLE" to "Your approval couldn't be checked just now. Try again.",
        "HARDWARE_SIGNATURE_REQUIRED" to "This phone's security key didn't sign. Try again.",
        "NOT_AUTHENTICATED" to "The secure connection was reset. Try again.",
        "NOT_CONNECTED" to "No secure connection right now. Check your internet connection and try again.",
        "RISK_ENGINE_UNAVAILABLE" to "The security check isn't available right now. Try again in a moment.",
        "TIMEOUT" to "No answer in time. Check your internet connection and try again.",
    ),
    /** The Approve button after a retryable refusal of an approval. */
    val tryAgain: String = "Try again",
    val close: String = "Close",
    val reconfirmTitle: String = "Was this you?",
    val reconfirmBody: String = "You approved \"%s\" %s. If someone talked you into it, take it back now.",
    val reconfirmSituation: Map<String, String> = mapOf(
        "call" to "while you were on a phone call", "screen" to "while your screen was being shared",
        "remote" to "while your phone could be controlled remotely", "answers" to "after answering the safety questions",
    ),
    val reconfirmYes: String = "Yes, it was me",
    val reconfirmNo: String = "No, someone told me to",
    val reconfirmLater: String = "Ask me later",
    val reconfirmDoneYes: String = "Thanks. The approval is confirmed.",
    val reconfirmDoneNo: String = "Taken back. Your approvals are paused and %s has been told.",
    val offlineTitle: String = "Offline code",
    val offlineBody: String = "Type this code on the other screen. It changes every 30 seconds.",
    val offlineShow: String = "Show my offline code",
    val offlineClockOff: String = "Your phone's clock is %s minutes off. The code follows the real time. If someone asked you to change the clock, it is a scam.",
    /** The small line under every screen. Translate it if you like, but keep the name Touchque in it: a text without it shows this English default. */
    val securedBy: String = "Secured by Touchque",
) {
    /** The line as the screens show it: [securedBy], or the default when it leaves out Touchque. */
    val attribution: String get() = if (securedBy.contains("Touchque")) securedBy else TouchqueStrings().securedBy

    /** The line for a retryable refusal: its own text, else the generic APPROVE_FAILED one; never the server's developer text. */
    internal fun retryLine(code: String?): String =
        code?.let { refused[it] } ?: refused["APPROVE_FAILED"] ?: TouchqueStrings().refused.getValue("APPROVE_FAILED")
}

internal fun String.fill(vararg args: String): String {
    var out = this
    for (a in args) {
        val i = out.indexOf("%s")
        if (i < 0) break
        out = out.substring(0, i) + a + out.substring(i + 2)
    }
    return out
}
