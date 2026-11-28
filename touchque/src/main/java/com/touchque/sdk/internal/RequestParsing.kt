package com.touchque.sdk.internal

import com.touchque.sdk.TouchqueRequest
import org.json.JSONObject
import java.time.Instant

/** The payload of the server's login_request event. Missing fields are tolerated. */
internal object RequestParsing {
    private val knownReasons = setOf(
        "anonymizer_tor", "device_compromised", "recent_fraud_report", "hosting_provider", "unusual_travel",
        "location_unverified", "new_country", "phishing_site", "call_active",
    )

    fun parse(d: JSONObject): TouchqueRequest? {
        val id = d.str("requestId") ?: return null
        val user = d.str("externalUsername") ?: return null
        val iid = d.str("integrationId") ?: return null
        val integration = d.optJSONObject("integration") ?: JSONObject()
        val typeInfo = d.optJSONObject("typeInfo") ?: JSONObject()
        val device = d.optJSONObject("device")
        val created = time(d.str("createdAt")) ?: System.currentTimeMillis()
        val expires = time(d.str("expiresAt")) ?: (created + 30_000)
        val details = d.optJSONArray("details")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val label = o.str("label") ?: return@mapNotNull null
                TouchqueRequest.Detail(label, o.optString("value"))
            }
        } ?: emptyList()
        val digits = d.opt("challengeDigits")?.toString()?.toIntOrNull()
        return TouchqueRequest(
            id = id,
            type = d.str("type") ?: "LOGIN",
            title = typeInfo.str("name") ?: d.str("action") ?: "Approval",
            summary = typeInfo.optString("description"),
            critical = typeInfo.optBoolean("critical", false),
            externalUsername = user,
            integrationId = iid,
            companyName = integration.str("companyName").orEmpty(),
            brandColor = integration.str("color") ?: "#007AFF",
            referenceId = d.str("referenceId"),
            createdAtMs = created,
            expiresAtMs = expires,
            details = details,
            origin = TouchqueRequest.Origin(d.str("location"), d.str("clientIp"), device?.str("browser"), device?.str("os"), device?.str("deviceType")),
            numberDigits = digits?.takeIf { it > 0 },
            risk = risk(d.optJSONObject("riskContext")),
            mirror = mirror(d.optJSONObject("mirror")),
            codeReply = codeReply(d.optJSONObject("reply")),
            callAware = isTrue(d.opt("shield")),
            questions = questions(d.optJSONObject("secondThought")),
        )
    }

    fun questions(o: JSONObject?): List<TouchqueRequest.Question> {
        val arr = o?.optJSONArray("questions") ?: return emptyList()
        return (0 until minOf(arr.length(), 2)).mapNotNull { i ->
            val q = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = q.str("id") ?: return@mapNotNull null
            TouchqueRequest.Question(id, q.str("text") ?: return@mapNotNull null)
        }
    }

    fun risk(o: JSONObject?): TouchqueRequest.Risk? {
        o ?: return null
        val reasons = o.optJSONArray("reasons")?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { r -> r in knownReasons } } } ?: emptyList()
        var level = o.optString("level", "none").takeIf { it in setOf("none", "elevated", "high") } ?: "none"
        if (level == "none" && reasons.isNotEmpty()) level = "elevated"
        return TouchqueRequest.Risk(level, reasons)
    }

    fun mirror(o: JSONObject?): TouchqueRequest.Mirror? {
        val verdict = o?.str("verdict") ?: return null
        return TouchqueRequest.Mirror(verdict, VishingShield.displayHost(o.str("origin")))
    }

    fun codeReply(o: JSONObject?): TouchqueRequest.CodeReply? {
        if (o == null || o.optString("kind") != "code") return null
        val key = o.str("key")?.let { B64.decodeUrl(it) } ?: return null
        if (key.size != 65 || key[0] != 0x04.toByte()) return null
        return TouchqueRequest.CodeReply(
            o.str("channel"), o.str("target")?.take(40), maxOf(1, o.optInt("minLength", 4)), minOf(32, o.optInt("maxLength", 12)), key,
        )
    }

    fun isTrue(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is Number -> v.toInt() == 1
        is String -> v == "1" || v == "true"
        else -> false
    }

    private fun JSONObject.str(key: String): String? = if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null
    private fun time(s: String?): Long? = s?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
}
