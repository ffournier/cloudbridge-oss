// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.security

/**
 * A further Keystore key registered with the hub at pairing, next to the step-up key. Only a build type may provide
 * one (stable builds provide none). It follows the same attempt-safe life cycle as [StepUpKeyRing]: each pairing
 * attempt generates its own key, only that attempt commits or discards it, and a commit deletes every other key of the
 * slot.
 */
interface PairingKeySlot {
    /** Generates this attempt's key and returns its public key. Throws if the phone cannot hold one. */
    fun generatePending(): PendingStepUpKey

    /** The hub accepted the pairing: [key] becomes the slot's key; every other key of the slot is deleted. */
    fun commit(key: PendingStepUpKey): Boolean

    /** The pairing failed: only [key] is deleted. */
    fun discard(key: PendingStepUpKey)

    /** Unpair, or paired without this key: every key of the slot is deleted. */
    fun delete()

    /** App start: deletes keys of interrupted attempts (neither active nor in flight). */
    fun cleanupOrphans(): Int
}
