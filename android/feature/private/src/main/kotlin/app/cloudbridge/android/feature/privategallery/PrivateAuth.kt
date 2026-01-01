// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import kotlin.coroutines.cancellation.CancellationException

enum class PrivateAvailability {
    AVAILABLE,
    /** The phone has no PIN, pattern or password, so nothing can gate the gallery. */
    NO_SCREEN_LOCK,
    /** No enrolled class 3 (strong) biometric, or Android older than 11. */
    UNSUPPORTED,
    /** This pairing has no Hidden album key (paired before it existed, or without a strong biometric): re-pair. */
    NO_PRIVATE_KEY,
    /** Android invalidated the Hidden album key because a biometric was enrolled or removed: re-pair. */
    KEY_INVALIDATED,
}

/**
 * The exact bytes the Hidden album key signs to open a private session (docs/api-reference.md §5a):
 * `"cloudbridge-private:v1:<client_id>:<nonce>"`. The domain string differs from the policy relaxation's
 * `cloudbridge-relax`, so neither signature is accepted for the other.
 */
object PrivateSessionPayload {
    const val DOMAIN = "cloudbridge-private:v1"
    private val CLIENT_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

    fun of(clientId: String, nonce: String): ByteArray {
        require(CLIENT_ID.matches(clientId)) { "invalid client id" }
        return "$DOMAIN:$clientId:$nonce".toByteArray(Charsets.UTF_8)
    }
}

/**
 * Signs the session payload with the Hidden album key through BiometricPrompt (BIOMETRIC_STRONG only). Returns null
 * when the user cancels or the prompt fails; throws [PrivateKeyUnusableException] when the key is missing or
 * invalidated (never falls back to another key or to the device credential).
 */
fun interface PrivateSigner {
    suspend fun sign(payload: ByteArray): ByteArray?
}

/** Result of one unlock attempt. Messages never contain ids, nonces or tokens. */
sealed interface UnlockResult {
    class Opened(val grant: PrivateSessionGrant) : UnlockResult
    data object Cancelled : UnlockResult

    /** [repairRequired]: only a new pairing of this phone can make the Hidden album usable again. */
    data class Refused(val message: String, val repairRequired: Boolean = false) : UnlockResult
}

/**
 * The only way into the gallery: fresh challenge → biometric signature over [PrivateSessionPayload] → hub session.
 * Pure Kotlin (no Android types) so the gate itself is unit-tested.
 */
class PrivateSessionOpener(
    private val api: PrivateAuthApi,
    private val clientId: String,
    private val signer: PrivateSigner,
) {
    suspend fun open(): UnlockResult {
        val challenge = try {
            api.challenge()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return refusal(e)
        }
        val signature = try {
            signer.sign(PrivateSessionPayload.of(clientId, challenge.nonce))
        } catch (e: PrivateKeyUnusableException) {
            return refusal(e)
        }
        if (signature == null) return UnlockResult.Cancelled
        return try {
            UnlockResult.Opened(api.openSession(challenge, signature))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            refusal(e)
        } finally {
            signature.fill(0)
        }
    }

    companion object {
        const val REPAIR_MESSAGE = "Pair this phone again (Settings) to use the Hidden album."
        const val INVALIDATED_MESSAGE =
            "A fingerprint or face was added or removed on this phone, so the Hidden album's key was switched off. " +
                REPAIR_MESSAGE

        /** True when only a new pairing can help: no key on the phone or on the hub, or Android invalidated it. */
        fun needsRepair(e: Throwable): Boolean = when (e) {
            is PrivateKeyUnusableException -> true
            is PrivateDeniedException -> e.denial == PrivateDenial.REPAIR_REQUIRED
            is app.cloudbridge.android.core.network.HubHttpException -> e.status == 403 && e.code == PRIVATE_KEY_REQUIRED
            else -> false
        }

        fun refusal(e: Throwable): UnlockResult.Refused = UnlockResult.Refused(messageFor(e), needsRepair(e))

        fun messageFor(e: Throwable): String = when (e) {
            is PrivateKeyUnusableException ->
                if (e.state == PrivateKeyState.INVALIDATED) INVALIDATED_MESSAGE else REPAIR_MESSAGE
            is PrivateDeniedException -> when (e.denial) {
                PrivateDenial.REPAIR_REQUIRED -> REPAIR_MESSAGE
                PrivateDenial.VISIBILITY_UNVERIFIED ->
                    "Hidden photos stay locked until your Mac confirms which photos are hidden. Reconnect your Mac."
                PrivateDenial.MAC_OFFLINE -> OFFLINE_MESSAGE
                PrivateDenial.FORBIDDEN -> "The hub did not accept this confirmation. Try again, or pair this phone again."
                PrivateDenial.SESSION_ENDED -> "The hub no longer accepts this phone. Pair again in Settings."
            }
            is app.cloudbridge.android.core.network.HubHttpException -> when {
                e.status == 403 && e.code == PRIVATE_KEY_REQUIRED -> REPAIR_MESSAGE
                e.status == 404 -> "Hidden photos are not available on this hub."
                e.status == 429 -> "Too many attempts. Wait a moment and try again."
                else -> "Couldn't open hidden photos. Try again."
            }
            is java.io.IOException -> "Hub unreachable. Check that this phone can reach the hub."
            else -> "Couldn't open hidden photos. Try again."
        }
    }
}

/** The hub's answer when this device has no Hidden album key registered (docs/api-reference.md §5a). */
const val PRIVATE_KEY_REQUIRED = "private_key_required"

/**
 * The Hidden album's own gate: BIOMETRIC_STRONG only (no device-credential or weak-biometric fallback), on Android
 * 11+ with a secure lock screen and a usable Hidden album key from pairing.
 */
object PrivateAuth {
    const val AUTHENTICATORS = BIOMETRIC_STRONG

    fun availability(activity: Activity, keyState: PrivateKeyState): PrivateAvailability {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return PrivateAvailability.UNSUPPORTED
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isDeviceSecure != true) return PrivateAvailability.NO_SCREEN_LOCK
        if (BiometricManager.from(activity).canAuthenticate(AUTHENTICATORS) != BiometricManager.BIOMETRIC_SUCCESS) {
            return PrivateAvailability.UNSUPPORTED
        }
        return availabilityOf(keyState)
    }

    /** The key part of [availability] (pure, unit-tested). */
    fun availabilityOf(keyState: PrivateKeyState): PrivateAvailability = when (keyState) {
        PrivateKeyState.READY -> PrivateAvailability.AVAILABLE
        PrivateKeyState.MISSING -> PrivateAvailability.NO_PRIVATE_KEY
        PrivateKeyState.INVALIDATED -> PrivateAvailability.KEY_INVALIDATED
    }
}
