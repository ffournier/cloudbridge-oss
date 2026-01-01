// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.cloudbridge.android.core.security.PairingKeySlot
import app.cloudbridge.android.core.security.PendingStepUpKey
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.coroutines.resume

/*
 * The Hidden album's own Keystore key (project decision; see the threat model).
 *
 * The step-up key of §5b accepts a strong biometric OR the device credential, and is therefore not invalidated when a
 * biometric is enrolled: anyone who knows the PIN could enrol their own fingerprint and use it. The Hidden album
 * therefore has a separate key:
 * - EC P-256, non-exportable, StrongBox when the phone has one;
 * - usable ONLY after a class 3 biometric, for each single use (timeout 0, AUTH_BIOMETRIC_STRONG and nothing else):
 *   the PIN, pattern or password can never unlock it;
 * - permanently invalidated by Android when a biometric is enrolled (or all are removed);
 * - generated at pairing and registered with the hub then, and only then (the hub has no route to add or replace it).
 * An invalidated or missing key means "pair this phone again"; nothing ever falls back to the step-up key.
 */

/** The state of the Hidden album key on this phone. */
enum class PrivateKeyState {
    READY,
    /** No key: paired before this key existed, paired without a strong biometric, or unpaired. */
    MISSING,
    /** Android invalidated the key (a biometric was enrolled or removed). Only a new pairing can replace it. */
    INVALIDATED,
}

/** The Hidden album key cannot be used; the user must pair this phone again. */
class PrivateKeyUnusableException(val state: PrivateKeyState) : Exception("Hidden album key unusable: $state")

/**
 * The calls a key specification receives. [PrivateKeySpec.configure] is the single source of the key's parameters;
 * the Keystore backend forwards them to `KeyGenParameterSpec.Builder`, and tests record them (the Android framework
 * classes are stubs in JVM unit tests).
 */
interface PrivateKeySpecSink {
    fun signingKey(curve: String, digest: String)
    fun userAuthenticationRequired(required: Boolean)
    fun userAuthenticationParameters(timeoutSeconds: Int, authenticators: Int)
    fun invalidatedByBiometricEnrollment(invalidated: Boolean)
    fun strongBoxBacked(strongBox: Boolean)
}

object PrivateKeySpec {
    const val ALIAS_PREFIX = "cloudbridge_private_"
    const val CURVE = "secp256r1"
    const val DIGEST = KeyProperties.DIGEST_SHA256
    const val ALGORITHM = "SHA256withECDSA"

    /** 0 = every signature needs its own authentication (no validity window). */
    const val AUTH_TIMEOUT_SECONDS = 0

    /** Strong biometric only. Never KeyProperties.AUTH_DEVICE_CREDENTIAL. */
    const val KEY_AUTHENTICATORS = KeyProperties.AUTH_BIOMETRIC_STRONG

    fun configure(sink: PrivateKeySpecSink, strongBox: Boolean) {
        sink.signingKey(CURVE, DIGEST)
        sink.userAuthenticationRequired(true)
        sink.userAuthenticationParameters(AUTH_TIMEOUT_SECONDS, KEY_AUTHENTICATORS)
        sink.invalidatedByBiometricEnrollment(true)
        sink.strongBoxBacked(strongBox)
    }
}

/** Where Hidden album keys live: the Android Keystore in production, memory in tests. */
interface PrivateKeyBackend {
    fun aliases(): List<String>
    fun contains(alias: String): Boolean

    /** Generates a key with [PrivateKeySpec] and returns its public key (SPKI DER). */
    fun generate(alias: String): ByteArray
    fun delete(alias: String)

    /** Whether the key could be initialised for signing now (no authentication needed for that step). */
    fun probe(alias: String): PrivateKeyState
}

/** The persisted pointer to the active alias (a random name; no content of any kind). */
interface PrivateKeyPointer {
    fun active(): String?
    fun setActive(alias: String?)
}

/**
 * Attempt-safe bookkeeping of Hidden album keys, as [app.cloudbridge.android.core.security.StepUpKeyRing] does for
 * step-up keys. Only aliases with [PrivateKeySpec.ALIAS_PREFIX] are ever touched. Pure (no Android types).
 */
class PrivateKeyRing(
    private val backend: PrivateKeyBackend,
    private val pointer: PrivateKeyPointer,
    private val random: SecureRandom = SecureRandom(),
) : PairingKeySlot {
    private val inFlight = HashSet<String>()

    @Synchronized
    fun activeAlias(): String? = pointer.active()

    @Synchronized
    fun state(): PrivateKeyState {
        val alias = pointer.active() ?: return PrivateKeyState.MISSING
        return runCatching { backend.probe(alias) }.getOrDefault(PrivateKeyState.MISSING)
    }

    @Synchronized
    override fun generatePending(): PendingStepUpKey {
        var alias: String
        do {
            alias = PrivateKeySpec.ALIAS_PREFIX + ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        } while (backend.contains(alias) || alias == pointer.active())
        val public = backend.generate(alias)
        inFlight += alias
        return PendingStepUpKey(alias, public)
    }

    @Synchronized
    override fun commit(key: PendingStepUpKey): Boolean {
        inFlight -= key.alias
        if (!isOwnAlias(key.alias) || !runCatching { backend.contains(key.alias) }.getOrDefault(false)) return false
        pointer.setActive(key.alias)
        for (other in ownAliases()) if (other != key.alias) runCatching { backend.delete(other) }
        inFlight.clear()
        return true
    }

    @Synchronized
    override fun discard(key: PendingStepUpKey) {
        inFlight -= key.alias
        if (isOwnAlias(key.alias) && key.alias != pointer.active()) runCatching { backend.delete(key.alias) }
    }

    @Synchronized
    override fun delete() {
        for (alias in ownAliases()) runCatching { backend.delete(alias) }
        inFlight.clear()
        pointer.setActive(null)
    }

    @Synchronized
    override fun cleanupOrphans(): Int {
        val active = pointer.active()
        var deleted = 0
        for (alias in ownAliases()) {
            if (alias == active || alias in inFlight) continue
            if (runCatching { backend.delete(alias) }.isSuccess) deleted++
        }
        return deleted
    }

    private fun ownAliases(): List<String> =
        runCatching { backend.aliases() }.getOrDefault(emptyList()).filter(::isOwnAlias)

    companion object {
        fun isOwnAlias(alias: String): Boolean =
            alias.startsWith(PrivateKeySpec.ALIAS_PREFIX) && alias.length > PrivateKeySpec.ALIAS_PREFIX.length
    }
}

/**
 * The Hidden album key on this phone: generated at pairing ([PairingKeySlot]), used only through [sign].
 */
class PrivateGalleryKeyStore internal constructor(private val ring: PrivateKeyRing) : PairingKeySlot by ring {
    constructor(context: Context) : this(
        PrivateKeyRing(AndroidKeystorePrivateKeyBackend(), PrefsPrivateKeyPointer(context.applicationContext)),
    )

    fun state(): PrivateKeyState = ring.state()

    /**
     * Shows BiometricPrompt restricted to [PrivateAuth.AUTHENTICATORS] (strong biometric only, no PIN option) with a
     * CryptoObject on the Hidden album key and signs [payload]. Returns null if the user cancels or the prompt fails.
     * Throws [PrivateKeyUnusableException] if the key is missing or invalidated: the caller must not fall back.
     */
    suspend fun sign(activity: FragmentActivity, payload: ByteArray, title: String, subtitle: String): ByteArray? {
        val alias = ring.activeAlias() ?: throw PrivateKeyUnusableException(PrivateKeyState.MISSING)
        val key = runCatching { keyStore().getKey(alias, null) as? PrivateKey }.getOrNull()
            ?: throw PrivateKeyUnusableException(PrivateKeyState.MISSING)
        val signature = try {
            Signature.getInstance(PrivateKeySpec.ALGORITHM).apply { initSign(key) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw PrivateKeyUnusableException(PrivateKeyState.INVALIDATED)
        } catch (e: GeneralSecurityException) {
            // A transient Keystore error is not an invalidation: fail this attempt, let the user retry (review L2).
            return null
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
                .setAllowedAuthenticators(PrivateAuth.AUTHENTICATORS)
                .setNegativeButtonText("Cancel")
                .setConfirmationRequired(true)
                .build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))
            cont.invokeOnCancellation { runCatching { prompt.cancelAuthentication() } }
        } ?: return null
        return try {
            unlocked.update(payload)
            unlocked.sign()
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw PrivateKeyUnusableException(PrivateKeyState.INVALIDATED)
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    internal companion object {
        const val KEYSTORE = "AndroidKeyStore"

        fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    }
}

internal class AndroidKeystorePrivateKeyBackend : PrivateKeyBackend {
    private fun ks() = PrivateGalleryKeyStore.keyStore()

    override fun aliases(): List<String> = ks().aliases().toList()

    override fun contains(alias: String): Boolean = ks().containsAlias(alias)

    override fun generate(alias: String): ByteArray {
        // The Hidden album needs Android 11+ (PrivateAuth): biometric-only per-use keys are specified with
        // setUserAuthenticationParameters there. Generation fails (and the pairing goes on without this key) when no
        // strong biometric is enrolled.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) throw GeneralSecurityException("Android 11 or later required")
        return try {
            generateR(alias, strongBox = true)
        } catch (e: StrongBoxUnavailableException) {
            runCatching { delete(alias) }
            generateR(alias, strongBox = false)
        } catch (e: java.security.ProviderException) {
            // Some StrongBox implementations fail with another ProviderException (review L3): retry in the TEE. The
            // retry still uses the same biometric-only parameters, so it fails the same way if none is enrolled.
            runCatching { delete(alias) }
            generateR(alias, strongBox = false)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun generateR(alias: String, strongBox: Boolean): ByteArray {
        val builder = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
        PrivateKeySpec.configure(BuilderSink(builder), strongBox)
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PrivateGalleryKeyStore.KEYSTORE)
        kpg.initialize(builder.build())
        return kpg.generateKeyPair().public.encoded
    }

    override fun delete(alias: String) {
        val ks = ks()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    override fun probe(alias: String): PrivateKeyState {
        val key = runCatching { ks().getKey(alias, null) as? PrivateKey }.getOrNull() ?: return PrivateKeyState.MISSING
        return try {
            Signature.getInstance(PrivateKeySpec.ALGORITHM).initSign(key)
            PrivateKeyState.READY
        } catch (e: KeyPermanentlyInvalidatedException) {
            PrivateKeyState.INVALIDATED
        } catch (e: GeneralSecurityException) {
            // Not an invalidation (review L2): report READY; a real failure surfaces at signing and is retryable.
            PrivateKeyState.READY
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private class BuilderSink(private val b: KeyGenParameterSpec.Builder) : PrivateKeySpecSink {
        override fun signingKey(curve: String, digest: String) {
            b.setAlgorithmParameterSpec(ECGenParameterSpec(curve))
            b.setDigests(digest)
        }

        override fun userAuthenticationRequired(required: Boolean) {
            b.setUserAuthenticationRequired(required)
        }

        override fun userAuthenticationParameters(timeoutSeconds: Int, authenticators: Int) {
            b.setUserAuthenticationParameters(timeoutSeconds, authenticators)
        }

        override fun invalidatedByBiometricEnrollment(invalidated: Boolean) {
            b.setInvalidatedByBiometricEnrollment(invalidated)
        }

        override fun strongBoxBacked(strongBox: Boolean) {
            b.setIsStrongBoxBacked(strongBox)
        }
    }
}

// commit(), not apply(): the pointer must be on disk before pairing reports success. It holds a random alias only.
@SuppressLint("ApplySharedPref")
internal class PrefsPrivateKeyPointer(context: Context) : PrivateKeyPointer {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun active(): String? = prefs.getString(K_ACTIVE, null)

    override fun setActive(alias: String?) {
        val edit = prefs.edit()
        if (alias != null) edit.putString(K_ACTIVE, alias) else edit.remove(K_ACTIVE)
        edit.commit()
    }

    private companion object {
        const val PREFS = "cloudbridge_private_key"
        const val K_ACTIVE = "active_alias"
    }
}
