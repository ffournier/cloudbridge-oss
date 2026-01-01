// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import app.cloudbridge.android.core.data.visibility.VisibilityPolicy
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.StepUpMessage
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.Base64

/**
 * Signs with the Keystore step-up key through BiometricPrompt + CryptoObject (BIOMETRIC_STRONG or DEVICE_CREDENTIAL).
 * Returns the DER ECDSA-SHA256 signature, or null if the user cancels, authentication fails, or the key is gone.
 */
fun interface StepUpSigner {
    suspend fun sign(payload: ByteArray): ByteArray?

    /** False when no step-up key exists (e.g. no screen lock at pairing): the phone can only tighten privacy. */
    fun isAvailable(): Boolean = true
}

/** The explicit "I understand the risk" dialog required before Extended. True only if the user accepts. */
fun interface ExtendedRiskConsent {
    suspend fun confirm(): Boolean
}

/** Hub side of a policy change (docs/api-reference.md §5b). */
interface VisibilityPolicyGateway {
    /** The hub's current effective window, fetched fresh right before the change. Null if unknown. */
    suspend fun currentWindowS(): Long?

    /** `POST /api/v1/visibility/challenge` → nonce. */
    suspend fun challenge(): String

    /** `PUT /api/v1/visibility/policy`; [nonce] and base64 [signature] only for relaxing. */
    suspend fun put(policy: VisibilityPolicy, extendedConsent: Boolean, nonce: String?, signature: String?)

    /** Full visibility + revocation sync, after an aborted change (cancelled prompt or declined consent). */
    suspend fun resync()
}

sealed interface PolicyChangeResult {
    /** [reverifying]: the change relaxed the policy, so the hub cleared `verified_at` until the next sweep. */
    data class Applied(val policy: VisibilityPolicy, val reverifying: Boolean = false) : PolicyChangeResult
    data object Unchanged : PolicyChangeResult
    data object ConsentDeclined : PolicyChangeResult
    data object AuthenticationFailed : PolicyChangeResult
    /** No step-up key on this phone: it can only tighten privacy. */
    data object StepUpUnavailable : PolicyChangeResult
    data class Failed(val message: String) : PolicyChangeResult
}

const val ONLY_TIGHTEN_MESSAGE =
    "This phone can only tighten privacy: it has no confirmation key. Make sure a fingerprint or screen lock is set, then tap Pair again to create one."

/**
 * Hidden-photo protection policy changes (docs/api-reference.md §5b, review M3):
 * - "Relaxing" means the target window is longer than the hub's current window, fetched fresh right before the
 *   change. If that can't be fetched, anything but Strict counts as relaxing.
 * - Tightening: plain `PUT`, no prompt and no signature.
 * - Relaxing: (Extended: the consent dialog first), then a hub challenge. The step-up key then signs
 *   `cloudbridge-relax:v1:<policy>:<nonce>` behind BiometricPrompt, and the `PUT` carries `nonce` and `signature`.
 *   The hub verifies the signature against the public key registered at pairing, so a stolen bearer token alone
 *   can't relax the policy.
 */
class VisibilityPolicyChanger(private val gateway: VisibilityPolicyGateway) {

    fun isRelaxing(currentWindowS: Long?, target: VisibilityPolicy): Boolean =
        target != VisibilityPolicy.STRICT && target.windowS > (currentWindowS ?: 0L)

    suspend fun change(
        current: VisibilityPolicy?,
        target: VisibilityPolicy,
        signer: StepUpSigner,
        consent: ExtendedRiskConsent,
    ): PolicyChangeResult = guarded {
        val hubWindow = try {
            gateway.currentWindowS()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // unknown: fail towards requiring the step-up
        }
        if (current == target && hubWindow == target.windowS) return@guarded PolicyChangeResult.Unchanged
        val extended = target == VisibilityPolicy.EXTENDED
        if (!isRelaxing(hubWindow, target)) {
            gateway.put(target, extended, null, null)
            return@guarded PolicyChangeResult.Applied(target)
        }
        if (!signer.isAvailable()) return@guarded PolicyChangeResult.StepUpUnavailable
        if (extended && !consent.confirm()) {
            resyncQuietly()
            return@guarded PolicyChangeResult.ConsentDeclined
        }
        val nonce = gateway.challenge()
        val signature = signer.sign(StepUpMessage.relax(target.wire, nonce))
        if (signature == null) {
            resyncQuietly() // NEW-6: a cancelled prompt leaves no stale state behind
            return@guarded PolicyChangeResult.AuthenticationFailed
        }
        gateway.put(target, extended, nonce, Base64.getEncoder().encodeToString(signature))
        PolicyChangeResult.Applied(target, reverifying = true)
    }

    private suspend fun resyncQuietly() {
        try {
            gateway.resync()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private inline fun guarded(block: () -> PolicyChangeResult): PolicyChangeResult = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: HubHttpException) {
        PolicyChangeResult.Failed(
            when {
                e.code == "stepup_required" ->
                    "This phone has no confirmation key registered with the hub. Pair it again to relax protection."
                e.status == 401 || e.status == 403 -> "The hub rejected the confirmation. The policy was not changed."
                else -> "The hub refused the change (${e.status})."
            },
        )
    } catch (e: IOException) {
        PolicyChangeResult.Failed("Hub unreachable. The policy was not changed.")
    } catch (e: IllegalStateException) {
        PolicyChangeResult.Failed(e.message ?: "The policy was not changed.")
    }
}
