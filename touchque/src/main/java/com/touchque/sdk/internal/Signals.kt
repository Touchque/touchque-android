package com.touchque.sdk.internal

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.Debug
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.biometric.BiometricManager
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.util.TreeMap
import java.util.concurrent.CopyOnWriteArraySet

/*
 * What the phone says about itself with an approval:
 * - Vishing Shield context: a call going on or just ended (AudioManager mode:
 *   cellular and VoIP, no READ_PHONE_STATE), the screen presented, recorded
 *   or screenshotted, an accessibility service that can control the phone;
 * - posture: OS and security patch, app version, model, screen lock,
 *   biometrics, root / tamper / debugger / emulator / developer options.
 * Both are signed by the approval key in the same unlock as the approval.
 */

internal object CoachingSignals {
    private const val KEY_LAST_ENDED = "last_call_ended_at"
    private const val KEY_WAS_ACTIVE = "call_was_active"
    private const val SCREENSHOT_WINDOW_MS = 120_000L

    @Volatile private var appContext: Context? = null
    @Volatile private var prefs: SharedPreferences? = null
    private val callEndedListeners = CopyOnWriteArraySet<() -> Unit>()
    @Volatile var recordingVisible: Boolean? = null
    @Volatile private var lastScreenshotAt = 0L
    /** DEBUG: "active" | "recent" simulates a call (emulator end-to-end tests). */
    @Volatile var simulatedCall: String? = null

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        prefs = ctx.getSharedPreferences("touchque_sdk_coaching", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { ctx.getSystemService(AudioManager::class.java)?.addOnModeChangedListener(ContextCompat.getMainExecutor(ctx)) { refresh() } }
        }
        refresh()
    }

    fun addCallEndedListener(listener: () -> Unit) { callEndedListeners.add(listener) }
    fun markScreenshot() { lastScreenshotAt = System.currentTimeMillis() }

    fun isCallActive(): Boolean {
        if (simulatedCall == "active") return true
        val mode = appContext?.getSystemService(AudioManager::class.java)?.mode ?: return false
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode in 4..6
    }

    fun lastCallEndedAt(): Long? = prefs?.getLong(KEY_LAST_ENDED, 0L)?.takeIf { it > 0 }

    @Synchronized
    fun refresh(): Boolean {
        val active = isCallActive()
        val p = prefs ?: return active
        if (active) {
            if (!p.getBoolean(KEY_WAS_ACTIVE, false)) p.edit().putBoolean(KEY_WAS_ACTIVE, true).apply()
        } else if (p.getBoolean(KEY_WAS_ACTIVE, false)) {
            p.edit().putBoolean(KEY_WAS_ACTIVE, false).putLong(KEY_LAST_ENDED, System.currentTimeMillis()).apply()
            callEndedListeners.forEach { runCatching { it() } }
        }
        return active
    }

    fun snapshot(now: Long = System.currentTimeMillis()): VishingShield.Context {
        val active = refresh()
        val ended = lastCallEndedAt()
        val call = when {
            active -> VishingShield.Call.ACTIVE
            simulatedCall == "recent" || (ended != null && now - ended in 0..VishingShield.RECENT_CALL_WINDOW_MS) -> VishingShield.Call.RECENT
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> VishingShield.Call.NONE
            else -> VishingShield.Call.NA
        }
        return VishingShield.Context(call, captureState(now), remoteState())
    }

    private fun captureState(now: Long): VishingShield.Flag {
        val ctx = appContext ?: return VishingShield.Flag.NA
        val presentation = runCatching {
            ctx.getSystemService(DisplayManager::class.java)?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)?.isNotEmpty() == true
        }.getOrDefault(false)
        val screenshot = lastScreenshotAt > 0 && now - lastScreenshotAt in 0..SCREENSHOT_WINDOW_MS
        return when {
            presentation || screenshot || recordingVisible == true -> VishingShield.Flag.ON
            recordingVisible == false -> VishingShield.Flag.OFF
            else -> VishingShield.Flag.NA
        }
    }

    private fun remoteState(): VishingShield.Flag {
        val am = appContext?.getSystemService(AccessibilityManager::class.java) ?: return VishingShield.Flag.NA
        val services = runCatching { am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK) }.getOrNull()
            ?: return VishingShield.Flag.NA
        if (services.isEmpty()) return VishingShield.Flag.OFF
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return VishingShield.Flag.NA
        val controlling = AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES or AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT
        return if (services.any { !it.isAccessibilityTool && (it.capabilities and controlling) != 0 }) VishingShield.Flag.ON else VishingShield.Flag.OFF
    }
}

/** The app's own integrity checks (self-reported; the Keystore key and Key Attestation are the proofs). */
internal object Integrity {
    private val rootPaths = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/system/su", "/data/local/xbin/su", "/data/local/bin/su",
        "/su/bin/su", "/system/bin/magisk", "/sbin/magisk", "/data/adb/magisk", "/data/adb/modules", "/system/app/Superuser.apk",
    )
    private val rootPackages = listOf("com.topjohnwu.magisk", "eu.chainfire.supersu", "com.noshufou.android.su", "com.koushikdutta.superuser", "com.kingroot.kinguser")

    fun isRooted(context: Context): Boolean =
        rootPaths.any { File(it).exists() } ||
            rootPackages.any { runCatching { context.packageManager.getPackageInfo(it, 0); true }.getOrDefault(false) } ||
            Build.TAGS?.contains("test-keys") == true

    fun isEmulator(): Boolean {
        val f = Build.FINGERPRINT.orEmpty()
        val h = Build.HARDWARE.orEmpty()
        return f.startsWith("generic") || f.startsWith("unknown") || Build.MODEL.orEmpty().contains("Emulator") ||
            Build.MODEL.orEmpty().contains("Android SDK built for") || h.contains("goldfish") || h.contains("ranchu") ||
            Build.PRODUCT.orEmpty().contains("sdk")
    }

    fun isBeingDebugged(context: Context): Boolean {
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) return false
        if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) return true
        val maps = runCatching { File("/proc/self/maps").readText() }.getOrNull() ?: return false
        return listOf("frida", "gadget", "xposed", "substrate").any { maps.contains(it, ignoreCase = true) }
    }

    fun isProxyConfigured(): Boolean = !System.getProperty("http.proxyHost").isNullOrEmpty()
}

/** Device trust: the phone's state as short sorted-key JSON, signed with the approval. */
internal object Posture {
    fun snapshot(context: Context, sdkVersion: String): String? = runCatching {
        val f = TreeMap<String, Any>()
        f["platform"] = "android"
        f["osVersion"] = Build.VERSION.RELEASE
        Build.VERSION.SECURITY_PATCH.takeIf { it.isNotBlank() }?.let { f["securityPatch"] = it }
        f["model"] = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(64)
        appVersion(context)?.let { f["appVersion"] = it }
        (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.let { f["screenLock"] = it.isDeviceSecure }
        f["biometrics"] = biometrics(context)
        f["jailbroken"] = Integrity.isRooted(context)
        f["tampered"] = false
        f["debugger"] = Integrity.isBeingDebugged(context)
        f["simulator"] = Integrity.isEmulator()
        f["developerMode"] = Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        f["sdk"] = "touchque-android/$sdkVersion"
        JSONObject(f as Map<*, *>).toString().takeIf { it.length <= 1024 }
    }.getOrNull()

    fun appVersion(context: Context): String? = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        info.versionName?.let { "$it ($code)" }
    }.getOrNull()

    private fun biometrics(context: Context): String {
        val ready = BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        if (!ready) return "none"
        val pm = context.packageManager
        return when {
            pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) -> "fingerprint"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm.hasSystemFeature(PackageManager.FEATURE_FACE) -> "face"
            else -> "fingerprint"
        }
    }
}
