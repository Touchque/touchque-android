package com.touchque.sdk.internal

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.touchque.sdk.TouchqueException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume

/*
 * Where the SDK keeps its secrets: SharedPreferences encrypted with an
 * AES key in the Android Keystore (never in plain text), and the P-256 approval /
 * offline keys, which never leave the Keystore. Aliases and preference names are
 * the SDK's own, apart from anything in your app. The app keeps them out of
 * backups and device-to-device transfers (the README's backup rules: the
 * touchque_sdk*.xml preferences and the touchque_sdk_logo file); a restored copy
 * could not be decrypted anyway.
 */

private const val KEYSTORE = "AndroidKeyStore"

internal class Storage(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("touchque_sdk", Context.MODE_PRIVATE)
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }

    enum class Key { DEVICE_ID, DEVICE_SECRET, ENROLLMENT, OFFLINE_CONFIG, PUSH_TOKEN }

    operator fun get(key: Key): String? = prefs.getString(key.name, null)?.let { decrypt(it) }

    operator fun set(key: Key, value: String?) {
        prefs.edit().apply { if (value == null) remove(key.name) else putString(key.name, encrypt(value)) }.commit()
    }

    /**
     * Drops the enrollment. The app's push token stays: FCM hands it over once
     * (onNewToken), often before the user signs in, and the next enroll sends it.
     */
    fun clear() {
        prefs.edit().apply { prefs.all.keys.filter { it != Key.PUSH_TOKEN.name }.forEach { remove(it) } }.commit()
    }

    private fun aesKey(): SecretKey {
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = { strongBox: Boolean ->
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .apply { if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(true) }
                .build()
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        return runCatching { generator.init(spec(true)); generator.generateKey() }
            .getOrElse { generator.init(spec(false)); generator.generateKey() }
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, aesKey()) }
        return B64.encode(cipher.iv) + "." + B64.encode(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    private fun decrypt(stored: String): String? = runCatching {
        val (iv, data) = stored.split(".", limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, aesKey(), GCMParameterSpec(128, B64.decode(iv))) }
        String(cipher.doFinal(B64.decode(data)), Charsets.UTF_8)
    }.getOrNull()

    private companion object {
        const val ALIAS = "touchque_sdk_storage"
    }
}

/**
 * The P-256 approval key in the Android Keystore (StrongBox when there is
 * one); Android 11+ (before that, approvals use the deviceSecret proof).
 *
 * A time-bound key: Android lets it sign for 15 seconds after the user last
 * authenticated on this phone with strong biometrics or the screen lock. That is
 * any such authentication, not only the SDK's BiometricPrompt: unlocking the
 * phone opens the same 15 seconds. The SDK signs only right after its own prompt
 * (the approval, its call context, the answers and the posture, in that one
 * window), but other code running in the app's process could also use the key
 * within a window. A key that needs a prompt for every signature (a
 * BiometricPrompt CryptoObject) would need a change of the approval protocol.
 */
internal object HardwareKey {
    private const val ALIAS = "touchque_sdk_approval_key"
    private const val AUTH_WINDOW_SECONDS = 15
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }

    val isAvailable: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val exists: Boolean get() = isAvailable && runCatching { keyStore.containsAlias(ALIAS) }.getOrDefault(false)

    /**
     * A fresh key, attested with `challenge` (the enrollment's, see
     * TQCrypto.androidEnrollChallenge: Key Attestation fixes the challenge when
     * the key is generated, so it binds the enrollment and the certificate
     * itself carries the key). Returns the public key (base64 X9.63) and the
     * attestation chain (base64 DER, leaf first) when the Keystore gives one.
     * Throws when no secure lock screen is set.
     */
    fun create(challenge: ByteArray): Pair<String, List<String>?> {
        delete()
        return generate(challenge)
    }

    private fun generate(attestationChallenge: ByteArray?): Pair<String, List<String>?> {
        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(true)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setUserAuthenticationParameters(AUTH_WINDOW_SECONDS, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                }
            }
            .setInvalidatedByBiometricEnrollment(false)
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(strongBox) }
            .apply { attestationChallenge?.let { setAttestationChallenge(it) } }
            .build()
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
        runCatching { generator.initialize(spec(true)); generator.generateKeyPair() }
            .getOrElse { generator.initialize(spec(false)); generator.generateKeyPair() }
        val publicKey = B64.encode(P256.x963(keyStore.getCertificate(ALIAS).publicKey as ECPublicKey))
        val chain = runCatching { keyStore.getCertificateChain(ALIAS)?.takeIf { it.size >= 2 }?.map { B64.encode(it.encoded) } }.getOrNull()
        return publicKey to chain
    }

    /** Within the authentication window only; null when there is no key or the window passed. */
    fun sign(message: String): String? {
        if (!exists) return null
        return runCatching {
            val key = keyStore.getKey(ALIAS, null) as PrivateKey
            B64.encode(Signature.getInstance("SHA256withECDSA").run { initSign(key); update(message.toByteArray(Charsets.UTF_8)); sign() })
        }.getOrNull()
    }

    /** The key is gone for good when the screen lock was removed. */
    val isInvalidated: Boolean
        get() {
            if (!isAvailable) return false
            return runCatching {
                if (!keyStore.containsAlias(ALIAS)) return false
                val key = keyStore.getKey(ALIAS, null) as? PrivateKey ?: return true
                Signature.getInstance("SHA256withECDSA").initSign(key)
                false
            }.getOrElse { it is KeyPermanentlyInvalidatedException }
        }

    fun delete() {
        runCatching { keyStore.deleteEntry(ALIAS) }
    }

    fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
}

/**
 * The offline code key: ECDH in the Keystore (Android 12+). The same kind of
 * time-bound key as the approval key: usable for 15 seconds after the user last
 * authenticated with strong biometrics or the screen lock (unlocking the phone
 * included); the SDK uses it right after its own prompt.
 */
internal object OfflineKey {
    private const val ALIAS = "touchque_sdk_offline_key"
    private const val AUTH_WINDOW_SECONDS = 15
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }

    val isAvailable: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val exists: Boolean get() = isAvailable && runCatching { keyStore.containsAlias(ALIAS) }.getOrDefault(false)

    fun publicKey(): String? {
        if (!isAvailable) return null
        return runCatching {
            if (!keyStore.containsAlias(ALIAS)) {
                val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_AGREE_KEY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(AUTH_WINDOW_SECONDS, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                    .setInvalidatedByBiometricEnrollment(false)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply { initialize(spec); generateKeyPair() }
            }
            B64.encode(P256.x963(keyStore.getCertificate(ALIAS).publicKey as ECPublicKey))
        }.getOrNull()
    }

    /** The key is gone for good when the screen lock was removed (asked without a prompt). */
    val isInvalidated: Boolean
        get() {
            if (!exists) return false
            return runCatching {
                val key = keyStore.getKey(ALIAS, null) as? PrivateKey ?: return true
                KeyAgreement.getInstance("ECDH", KEYSTORE).init(key)
                false
            }.getOrElse { it is KeyPermanentlyInvalidatedException }
        }

    /**
     * ECDH with the server's KEM key; only right after the user authenticated.
     * `offline_not_ready` when there is no key or it was invalidated (the screen
     * lock was removed), `hardware_key_unavailable` when the Keystore could not use it.
     */
    fun sharedSecret(serverKem: java.security.PublicKey): ByteArray {
        if (!exists) throw TouchqueException.offlineNotReady()
        val priv = runCatching { keyStore.getKey(ALIAS, null) as? PrivateKey }.getOrNull() ?: throw TouchqueException.offlineNotReady()
        return try {
            KeyAgreement.getInstance("ECDH", KEYSTORE).run { init(priv); doPhase(serverKem, true); generateSecret() }
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw TouchqueException.offlineNotReady()
        } catch (e: Exception) {
            throw TouchqueException.hardwareKey()
        }
    }

    fun delete() {
        runCatching { keyStore.deleteEntry(ALIAS) }
    }
}

/** BiometricPrompt with strong biometrics or the screen lock (what opens the Keystore keys). */
internal object Biometrics {
    private val authenticators: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    fun canAuthenticate(activity: FragmentActivity): Boolean =
        BiometricManager.from(activity).canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS

    suspend fun authenticate(activity: FragmentActivity, title: String, subtitle: String?): Boolean {
        if (!canAuthenticate(activity)) return false
        return suspendCancellableCoroutine { cont ->
            val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (cont.isActive) cont.resume(false)
                }
            })
            prompt.authenticate(
                BiometricPrompt.PromptInfo.Builder()
                    .setTitle(title)
                    .apply { subtitle?.let { setSubtitle(it) } }
                    .setAllowedAuthenticators(authenticators)
                    .setConfirmationRequired(false)
                    .build(),
            )
            cont.invokeOnCancellation { prompt.cancelAuthentication() }
        }
    }
}

/**
 * Touchque's clock for offline codes: each API response's Date header with
 * elapsedRealtime at that moment (it can't be set in Settings, keeps running
 * in sleep, resets at reboot — checked with the boot count).
 */
internal object TimeAnchor {
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private val prefs get() = appContext?.getSharedPreferences("touchque_sdk_time", Context.MODE_PRIVATE)
    private fun bootCount(): Int? = appContext?.let { Settings.Global.getInt(it.contentResolver, Settings.Global.BOOT_COUNT, -1) }?.takeIf { it >= 0 }

    fun record(serverEpochMs: Long?) {
        val p = prefs ?: return
        val boot = bootCount() ?: return
        if (serverEpochMs == null) return
        p.edit().putLong("server", serverEpochMs).putLong("elapsed", SystemClock.elapsedRealtime()).putInt("boot", boot).apply()
    }

    /** (epoch ms, anchored) */
    fun now(wallMs: Long = System.currentTimeMillis()): Pair<Long, Boolean> {
        val p = prefs ?: return wallMs to false
        val boot = bootCount()
        val elapsed = SystemClock.elapsedRealtime()
        if (!p.contains("server") || boot == null || boot != p.getInt("boot", -1) || elapsed < p.getLong("elapsed", 0)) return wallMs to false
        return (p.getLong("server", 0) + (elapsed - p.getLong("elapsed", 0))) to true
    }
}
