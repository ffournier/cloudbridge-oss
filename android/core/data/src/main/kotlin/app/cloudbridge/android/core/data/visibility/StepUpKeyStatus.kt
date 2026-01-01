// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.network.model.VisibilityInfo

/** What the hub last said about this device's step-up key (`stepup_key_sha256` of `GET /api/v1/visibility`). */
sealed interface HubStepUpKey {
    /** Not fetched in this process yet, offline, or a hub older than 0.2.2 that doesn't report it. */
    data object Unknown : HubStepUpKey

    /** [sha256] = lowercase hex digest of the registered SPKI DER; null = the hub holds no key for this device. */
    data class Reported(val sha256: String?) : HubStepUpKey

    companion object {
        fun from(info: VisibilityInfo): HubStepUpKey =
            if (info.stepUpKeyReported) Reported(info.stepUpKeySha256?.lowercase()) else Unknown
    }
}

/** Is the key on this phone the one the hub verifies relaxing changes against? */
enum class StepUpKeyStatus {
    /** The hub's digest matches the phone's active key. */
    REGISTERED,
    /** The hub has a key for this device, but the phone has none (deleted, invalidated, or lost to a race). */
    MISSING_LOCAL,
    /** Both have a key, but they differ: the hub would reject every signature. */
    MISMATCH,
    /** The hub holds no key for this device. */
    NOT_REGISTERED,
    /** The hub didn't report (offline, or older than 0.2.2). */
    UNKNOWN;

    companion object {
        fun derive(hub: HubStepUpKey, localSha256: String?): StepUpKeyStatus = when (hub) {
            HubStepUpKey.Unknown -> UNKNOWN
            is HubStepUpKey.Reported -> when {
                hub.sha256 == null -> NOT_REGISTERED
                localSha256 == null -> MISSING_LOCAL
                hub.sha256.equals(localSha256, ignoreCase = true) -> REGISTERED
                else -> MISMATCH
            }
        }
    }
}
