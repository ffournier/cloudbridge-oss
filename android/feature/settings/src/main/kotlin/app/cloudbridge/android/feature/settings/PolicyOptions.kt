// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import app.cloudbridge.android.core.data.visibility.HubStepUpKey
import app.cloudbridge.android.core.data.visibility.StepUpKeyStatus
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy

/** Why a policy option can't be chosen right now. [offersRepair]: show a "Pair again" action next to it. */
enum class PolicyUnavailable(val message: String, val offersRepair: Boolean) {
    NOT_PAIRED("Unavailable: phone not paired.", false),
    NO_SCREEN_LOCK("Unavailable: set up a fingerprint or screen lock in Android Settings.", false),
    KEY_NOT_REGISTERED(
        "Unavailable: this phone's confirmation key isn't registered with the hub. Tap Pair again to create a new one.",
        true,
    ),
    KEY_MISSING_LOCAL(
        "Unavailable: the hub expects a confirmation key that is no longer on this phone. Tap Pair again to create a new one.",
        true,
    ),
    KEY_MISMATCH(
        "Unavailable: this phone's confirmation key doesn't match the one registered with the hub. Tap Pair again to create a new one.",
        true,
    ),
}

data class PolicyOption(val policy: VisibilityPolicy, val unavailable: PolicyUnavailable?) {
    val enabled: Boolean get() = unavailable == null
}

/** What the phone knows about its own ability to confirm a relaxing change. */
data class StepUpEnvironment(
    /** Lowercase hex SHA-256 of the active step-up key's SPKI DER, or null if the phone has none. */
    val localKeySha256: String? = null,
    /** Strong biometric or device credential enrolled (the authenticators the key requires). */
    val canAuthenticate: Boolean = false,
) {
    val hasLocalKey: Boolean get() = localKeySha256 != null
}

/**
 * Pure availability rules for the hidden-photo protection options (unit tested).
 *
 * - Tightening (Strict, or any option no longer than the hub's current window) never needs the step-up: available
 *   whenever the phone is paired.
 * - Relaxing needs: paired, a screen lock the key can use, and a key the hub verifies against: REGISTERED, or
 *   UNKNOWN (hub offline / older than 0.2.2) with a key on the phone, since the hub still verifies the signature.
 * - Nothing here grants anything: the hub alone decides, and still requires the BiometricPrompt-bound signature.
 */
object PolicyOptions {
    fun isRelaxing(current: VisibilityPolicy?, target: VisibilityPolicy): Boolean =
        target != VisibilityPolicy.STRICT && target.windowS > (current?.windowS ?: 0L)

    fun availability(
        target: VisibilityPolicy,
        current: VisibilityPolicy?,
        paired: Boolean,
        keyStatus: StepUpKeyStatus,
        env: StepUpEnvironment,
    ): PolicyUnavailable? {
        if (!paired) return PolicyUnavailable.NOT_PAIRED
        if (!isRelaxing(current, target)) return null
        if (!env.canAuthenticate) return PolicyUnavailable.NO_SCREEN_LOCK
        return when (keyStatus) {
            StepUpKeyStatus.REGISTERED -> if (env.hasLocalKey) null else PolicyUnavailable.KEY_MISSING_LOCAL
            StepUpKeyStatus.UNKNOWN -> if (env.hasLocalKey) null else PolicyUnavailable.KEY_NOT_REGISTERED
            StepUpKeyStatus.NOT_REGISTERED -> PolicyUnavailable.KEY_NOT_REGISTERED
            StepUpKeyStatus.MISSING_LOCAL -> PolicyUnavailable.KEY_MISSING_LOCAL
            StepUpKeyStatus.MISMATCH -> PolicyUnavailable.KEY_MISMATCH
        }
    }

    fun options(
        current: VisibilityPolicy?,
        paired: Boolean,
        keyStatus: StepUpKeyStatus,
        env: StepUpEnvironment,
    ): List<PolicyOption> = VisibilityPolicy.entries.map { p ->
        PolicyOption(p, availability(p, current, paired, keyStatus, env))
    }

    /** The "Confirmation key: …" line. */
    fun keyLine(keyStatus: StepUpKeyStatus, env: StepUpEnvironment): String = "Confirmation key: " + when (keyStatus) {
        StepUpKeyStatus.REGISTERED -> "Registered ✓"
        StepUpKeyStatus.NOT_REGISTERED -> "Not registered with the hub"
        StepUpKeyStatus.MISSING_LOCAL -> "Missing on this phone"
        StepUpKeyStatus.MISMATCH -> "Doesn't match the hub"
        StepUpKeyStatus.UNKNOWN ->
            if (env.hasLocalKey) "On this phone (the hub couldn't confirm it yet)" else "None on this phone"
    }
}

object PolicyUi {
    fun build(current: VisibilityPolicy?, paired: Boolean, hubKey: HubStepUpKey, env: StepUpEnvironment): PolicyUiState {
        val status = StepUpKeyStatus.derive(hubKey, env.localKeySha256)
        return PolicyUiState(current, status, env, PolicyOptions.options(current, paired, status, env))
    }
}

/** UI state of the Privacy panel. */
data class PolicyUiState(
    /** The hub's policy: live status, else the persisted last-known value (display only). */
    val current: VisibilityPolicy? = null,
    val keyStatus: StepUpKeyStatus = StepUpKeyStatus.UNKNOWN,
    val env: StepUpEnvironment = StepUpEnvironment(),
    val options: List<PolicyOption> = emptyList(),
) {
    val keyLine: String get() = PolicyOptions.keyLine(keyStatus, env)
}
