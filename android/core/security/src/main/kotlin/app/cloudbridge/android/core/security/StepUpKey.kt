// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.security

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.coroutines.resume

/**
 * The key generated for ONE pairing attempt. Only the attempt that created it may commit or discard it, so two
 * attempts can never act on each other's key (regression: two concurrent pairings shared one alias).
 */
class PendingStepUpKey(val alias: String, val publicKeyDer: ByteArray)

/** Where step-up keys live. Android Keystore in production, in memory in tests. */
interface StepUpKeyBackend {
    fun aliases(): List<String>
    fun contains(alias: String): Boolean
    /** Generates a fresh user-authenticated P-256 key and returns its public key (X.509 SubjectPublicKeyInfo, DER). */
    fun generate(alias: String): ByteArray
    fun delete(alias: String)
    fun publicKey(alias: String): ByteArray?
}

/** The persisted pointer to the active key (written with commit(), see [StepUpKeyRing]). */
interface StepUpPointer {
    fun active(): String?
    fun setActive(alias: String?)
    /** Drops any pointer left by older versions (the 0.2.0 `pending_alias`). */
    fun clearLegacy()
}

/**
 * Attempt-safe bookkeeping of step-up keys (pure: no Android types, unit tested).
 *
 * - Every pairing attempt gets its own alias `cloudbridge_stepup_<random hex>` ([generatePending]).
 * - [commit] makes exactly that key active and deletes every OTHER CloudBridge step-up alias (older keys, legacy
 *   aliases, keys of abandoned attempts).
 * - [discard] deletes only its own key, never the active one.
 * - [cleanupOrphans] (app start) deletes keys that are neither active nor owned by an attempt in progress.
 * - All methods are synchronized, so a commit/discard can't interleave with another attempt's generate.
 */
class StepUpKeyRing(
    private val backend: StepUpKeyBackend,
    private val pointer: StepUpPointer,
    private val random: SecureRandom = SecureRandom(),
) {
    private val inFlight = HashSet<String>()

    @Synchronized
    fun activeAlias(): String? = pointer.active()

    /** True if an active step-up key exists; without it the phone can only tighten privacy. */
    @Synchronized
    fun hasKey(): Boolean = pointer.active()?.let { runCatching { backend.contains(it) }.getOrDefault(false) } ?: false

    /** Lowercase hex SHA-256 of the active key's SPKI DER (what the hub reports as `stepup_key_sha256`), or null. */
    @Synchronized
    fun publicKeySha256(): String? {
        val alias = pointer.active() ?: return null
        val der = runCatching { backend.publicKey(alias) }.getOrNull() ?: return null
        return sha256Hex(der)
    }

    @Synchronized
    fun generatePending(): PendingStepUpKey {
        var alias: String
        do {
            alias = PREFIX + ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        } while (backend.contains(alias) || alias == pointer.active())
        val public = backend.generate(alias)
        inFlight += alias
        return PendingStepUpKey(alias, public)
    }

    /** Pairing succeeded: [key] becomes active; every other step-up key is deleted. False if [key] no longer exists. */
    @Synchronized
    fun commit(key: PendingStepUpKey): Boolean {
        inFlight -= key.alias
        if (!runCatching { backend.contains(key.alias) }.getOrDefault(false)) return false
        pointer.setActive(key.alias)
        pointer.clearLegacy()
        for (other in stepUpAliases()) if (other != key.alias) runCatching { backend.delete(other) }
        inFlight.clear() // their keys were just deleted; a late commit of theirs returns false
        return true
    }

    /** Pairing failed: only [key] is deleted. The active key (if any) is never touched. */
    @Synchronized
    fun discard(key: PendingStepUpKey) {
        inFlight -= key.alias
        if (key.alias != pointer.active()) runCatching { backend.delete(key.alias) }
    }

    /** Final review L6 (app start): deletes keys of interrupted attempts. Keeps the active key and in-flight ones. */
    @Synchronized
    fun cleanupOrphans(): Int {
        val active = pointer.active()
        var deleted = 0
        for (alias in stepUpAliases()) {
            if (alias == active || alias in inFlight) continue
            if (runCatching { backend.delete(alias) }.isSuccess) deleted++
        }
        pointer.clearLegacy()
        return deleted
    }

    /** Unpair, or paired without a key: delete every step-up key. */
    @Synchronized
    fun deleteAll() {
        for (alias in stepUpAliases()) runCatching { backend.delete(alias) }
        inFlight.clear()
        pointer.setActive(null)
        pointer.clearLegacy()
    }

    private fun stepUpAliases(): List<String> = runCatching { backend.aliases() }.getOrDefault(emptyList()).filter(::isStepUpAlias)

    companion object {
        /** 0.2.0 aliases: still recognised so they are cleaned up, and a 0.2.0 active key keeps working. */
        const val LEGACY_ALIAS_A = "cloudbridge_stepup"
        const val LEGACY_ALIAS_B = "cloudbridge_stepup_next"
        const val PREFIX = "cloudbridge_stepup_"

        fun isStepUpAlias(alias: String): Boolean = alias == LEGACY_ALIAS_A || alias.startsWith(PREFIX)

        fun sha256Hex(der: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
    }
}

/**
 * Step-up key for relaxing hidden-photo protection (docs/api-reference.md §5b, reviews M3 and NEW-6).
 *
 * - EC P-256 in the Android Keystore, non-exportable. Every use needs user authentication: BIOMETRIC_STRONG or
 *   DEVICE_CREDENTIAL from API 30; strong biometric only on API 29.
 * - Each pairing attempt generates its own key ([generatePending]); only that attempt commits or discards it
 *   ([StepUpKeyRing]). The active key is replaced only after the hub accepted the pairing.
 * - Signing goes through BiometricPrompt with a CryptoObject on the active key.
 */
class StepUpKeyStore internal constructor(
    private val appContext: Context,
    private val ring: StepUpKeyRing,
) {
    constructor(context: Context) : this(
        context.applicationContext,
        StepUpKeyRing(AndroidKeystoreStepUpBackend(), PrefsStepUpPointer(context.applicationContext)),
    )

    fun hasKey(): Boolean = ring.hasKey()

    fun publicKeySha256(): String? = ring.publicKeySha256()

    /**
     * Generates a fresh key for one pairing attempt. Throws if the phone has no secure lock screen (the Keystore
     * refuses user-authenticated keys then).
     */
    fun generatePending(): PendingStepUpKey = ring.generatePending()

    fun commit(key: PendingStepUpKey): Boolean = ring.commit(key)

    fun discard(key: PendingStepUpKey) = ring.discard(key)

    fun cleanupOrphans(): Int = ring.cleanupOrphans()

    /** Unpair: delete every step-up key. */
    fun delete() = ring.deleteAll()

    /**
     * True if the phone can authenticate with the same authenticators the key requires (strong biometric or device
     * credential from API 30). Without it a relaxing change can never be confirmed.
     */
    fun canAuthenticate(): Boolean = runCatching {
        BiometricManager.from(appContext).canAuthenticate(authenticators()) == BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)

    private fun privateKey(): PrivateKey? = runCatching {
        ring.activeAlias()?.let { keyStore().getKey(it, null) as? PrivateKey }
    }.getOrNull()

    /**
     * Shows BiometricPrompt bound to the key and signs [payload] (DER ECDSA). Null if the user cancels, the prompt
     * fails, or the key is missing or invalidated (then the phone must be paired again).
     */
    suspend fun sign(activity: FragmentActivity, payload: ByteArray, title: String, subtitle: String): ByteArray? =
        sign(activity, payload, title, subtitle, authenticators())

    /**
     * As [sign], but restricted to [allowedAuthenticators] (a subset of what the key accepts, e.g. BIOMETRIC_STRONG
     * only for the Hidden album). Without DEVICE_CREDENTIAL the prompt shows a Cancel button.
     */
    suspend fun sign(
        activity: FragmentActivity,
        payload: ByteArray,
        title: String,
        subtitle: String,
        allowedAuthenticators: Int,
    ): ByteArray? {
        val key = privateKey() ?: return null
        val signature = try {
            Signature.getInstance(ALGORITHM).apply { initSign(key) }
        } catch (e: java.security.GeneralSecurityException) {
            return null // e.g. KeyPermanentlyInvalidatedException
        }
        val unlocked: Signature = suspendCancellableCoroutine<Signature?> { cont ->
            val prompt = BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (cont.isActive) cont.resume(result.cryptoObject?.signature)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(allowedAuthenticators)
                .setConfirmationRequired(true)
                .apply { if (allowedAuthenticators and DEVICE_CREDENTIAL == 0) setNegativeButtonText("Cancel") }
                .build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))
            cont.invokeOnCancellation { runCatching { prompt.cancelAuthentication() } }
        } ?: return null
        return try {
            unlocked.update(payload)
            unlocked.sign()
        } catch (e: java.security.GeneralSecurityException) {
            null
        }
    }

    companion object {
        internal const val KEYSTORE = "AndroidKeyStore"
        private const val ALGORITHM = "SHA256withECDSA"

        internal fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

        internal fun authenticators(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_STRONG
    }
}

internal class AndroidKeystoreStepUpBackend : StepUpKeyBackend {
    private fun ks() = StepUpKeyStore.keyStore()

    override fun aliases(): List<String> = ks().aliases().toList()

    override fun contains(alias: String): Boolean = ks().containsAlias(alias)

    override fun generate(alias: String): ByteArray {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(true)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                } else {
                    @Suppress("DEPRECATION")
                    setUserAuthenticationValidityDurationSeconds(-1) // per use, biometric only
                }
            }
            .build()
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, StepUpKeyStore.KEYSTORE)
        kpg.initialize(spec)
        return kpg.generateKeyPair().public.encoded
    }

    override fun delete(alias: String) {
        val ks = ks()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    override fun publicKey(alias: String): ByteArray? = ks().getCertificate(alias)?.publicKey?.encoded
}

// commit(), not apply(): the active alias pointer must be on disk before pairing reports success, or a crash could
// leave the app signing with a key the hub doesn't know.
@SuppressLint("ApplySharedPref")
internal class PrefsStepUpPointer(context: Context) : StepUpPointer {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun active(): String? = prefs.getString(K_ACTIVE, null)

    override fun setActive(alias: String?) {
        val edit = prefs.edit()
        if (alias != null) edit.putString(K_ACTIVE, alias) else edit.remove(K_ACTIVE)
        edit.commit()
    }

    override fun clearLegacy() {
        if (prefs.contains(K_LEGACY_PENDING)) prefs.edit().remove(K_LEGACY_PENDING).commit()
    }

    private companion object {
        const val PREFS = "cloudbridge_stepup"
        const val K_ACTIVE = "active_alias"
        const val K_LEGACY_PENDING = "pending_alias"
    }
}
