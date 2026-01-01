// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.network.HubVisibility
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** Hidden-photo protection policies (docs/api-reference.md §5b). Windows are fixed by the contract. */
enum class VisibilityPolicy(val wire: String, val windowS: Long, val label: String, val windowLabel: String) {
    STRICT("strict", 900, "Strict", "15 min"),
    BALANCED("balanced", 86_400, "Balanced", "24 h"),
    EXTENDED("extended", 604_800, "Extended", "7 days");

    companion object {
        fun fromWire(value: String?): VisibilityPolicy? = entries.firstOrNull { it.wire == value }
    }
}

/** The §5b disclosure, shown verbatim in the app. */
object VisibilityDisclosure {
    const val TEXT = "Photos you hide on another Apple device are only detected after your Mac receives the change. " +
        "Until then they may remain visible in CloudBridge for up to your policy's window."
}

/** Time sources (review M1). Injected so tests control them. */
interface VisibilityClock {
    /** Wall clock, epoch ms (UTC). Can be changed by the user. */
    fun wallMs(): Long

    /** Monotonic, counts deep sleep (`SystemClock.elapsedRealtime`). Resets at boot. */
    fun elapsedMs(): Long

    /** `Settings.Global.BOOT_COUNT`, or null if unavailable. */
    fun bootCount(): Int?
}

/** What the phone last learned from the hub about visibility. Persisted, so expiry is enforced offline too. */
data class VisibilitySnapshot(
    val policy: VisibilityPolicy? = null,
    val windowS: Long? = null,
    /** Hub `verified_at` (epoch ms, UTC). Null = never verified. */
    val verifiedAtMs: Long? = null,
    /** The hub said `expired:true` or answered `423`. Cleared only by a newer `/visibility` that says otherwise. */
    val hubExpired: Boolean = false,
    /** Hub `revoke_seq` at verification: the revocation cursor must reach it before content is shown. */
    val revokeSeq: Long? = null,
    /** Hub `Date` header of the answer (epoch ms). */
    val hubDateMs: Long? = null,
    /** `elapsedRealtime` when the answer was received. */
    val receivedElapsedMs: Long? = null,
    /** Boot count when the answer was received; a different boot invalidates [receivedElapsedMs]. */
    val bootCount: Int? = null,
    /** Highest age ever computed for this verification; the age never goes backwards (clock set back). */
    val ageHighWaterMs: Long = 0,
    /** Boot in which [ageAtAnchorMs] was fixed (review NEW-2: monotonic age after a reboot). */
    val anchorBoot: Int? = null,
    /** `max(wall − verified_at, high-water)` when the anchor was set, at [elapsedAtAnchorMs]. */
    val ageAtAnchorMs: Long? = null,
    val elapsedAtAnchorMs: Long? = null,
    /** Highest wall-clock time seen (60-s steps, kept across verifications), against clock rollback after a reboot. */
    val wallHighWaterMs: Long = 0,
) {
    /** Same hub verification (age continues) as [other]. */
    fun sameVerification(other: VisibilitySnapshot?): Boolean =
        other != null && other.verifiedAtMs == verifiedAtMs && other.policy == policy && other.windowS == windowS

    /** Review NEW-1: does replacing [previous] with this answer need a new revocation generation? */
    fun securityRelevantChange(previous: VisibilitySnapshot?, syncedSeq: Long?): Boolean {
        if (previous == null) return true
        if (policy != previous.policy || windowS != previous.windowS) return true
        if (verifiedAtMs != previous.verifiedAtMs || hubExpired != previous.hubExpired) return true
        val seq = revokeSeq
        if (seq == null) return previous.revokeSeq != null
        // Final review M1: a revoke_seq *below* the cursor (hub restored or rolled back) is as relevant as one above.
        return syncedSeq == null || seq != syncedSeq
    }


    companion object {
        val Unknown = VisibilitySnapshot()
    }
}

/** Whether the revocation feed has been applied up to the hub's `revoke_seq` since the last verification. */
enum class RevocationState { PENDING, CURRENT, FAILED }

/** What the UI needs. Content may be shown only when [contentBlocked] is false. */
data class VisibilityStatus(
    val loaded: Boolean,
    val expired: Boolean,
    val policy: VisibilityPolicy?,
    val windowS: Long?,
    val lastVerifiedAtMs: Long?,
    val revocations: RevocationState = RevocationState.PENDING,
    /** A relaxing change cleared the hub's `verified_at`; waiting for the next connector sweep. */
    val reverifying: Boolean = false,
    /** The startup wipe failed repeatedly (final review L2): old data couldn't be cleared. */
    val wipeFailed: Boolean = false,
) {
    val revocationsCurrent: Boolean get() = revocations == RevocationState.CURRENT

    /** H1: blocked until loaded, verified, unexpired, and purged up to date. */
    val contentBlocked: Boolean get() = !loaded || expired || !revocationsCurrent

    companion object {
        val Loading = VisibilityStatus(loaded = false, expired = true, policy = null, windowS = null, lastVerifiedAtMs = null)
    }
}

/**
 * Pure expiry rules (docs/api-reference.md §5b, review M1).
 *
 * Age = `(hubDate − verified_at) + (elapsedRealtime − receivedElapsed)` while the boot is the same, so changing the
 * wall clock has no effect. After a reboot it falls back to `wallNow − verified_at`. Either way the age never drops
 * below the persisted high-water mark. A clearly negative raw age is treated as expired.
 * Window = `min(hub window_s, policy window)`, capped at 7 days. Anything missing fails closed.
 */
object VisibilityRules {
    const val MAX_WINDOW_S = 604_800L

    /** HTTP `Date` has one-second resolution, so `verified_at` may be up to ~1 s after it. */
    const val NEGATIVE_TOLERANCE_MS = 2_000L

    /** After a reboot, a wall clock this far behind the wall-clock high-water mark means it was set back (M3). */
    const val WALL_ROLLBACK_TOLERANCE_MS = 5 * 60_000L

    /** Wall clock never earlier than the persisted high-water mark. */
    private fun effectiveWall(s: VisibilitySnapshot, clock: VisibilityClock): Long = maxOf(clock.wallMs(), s.wallHighWaterMs)

    fun windowMs(s: VisibilitySnapshot): Long? {
        val candidates = listOfNotNull(s.windowS?.takeIf { it > 0 }, s.policy?.windowS)
        return candidates.minOrNull()?.coerceAtMost(MAX_WINDOW_S)?.times(1000)
    }

    /**
     * Age used for the decision, or null = expired regardless. Fails closed when the snapshot was never verified,
     * when it lacks the hub `Date`/receipt/boot data, when BOOT_COUNT is unavailable now, or when the same-boot age
     * is clearly negative.
     * - Same boot as the answer: `(hubDate − verified_at) + (elapsed − receivedElapsed)`.
     * - Later boot with an anchor for it: `ageAtAnchor + (elapsed − elapsedAtAnchor)` (wall clock not used).
     * - Later boot, anchor not written yet: `max(wall − verified_at, high-water)`, exactly the value the anchor
     *   will hold.
     * Never below the high-water mark.
     */
    fun ageMs(s: VisibilitySnapshot, clock: VisibilityClock): Long? {
        val verified = s.verifiedAtMs ?: return null
        val bootNow = clock.bootCount() ?: return null
        val hubDate = s.hubDateMs ?: return null
        val received = s.receivedElapsedMs ?: return null
        val answerBoot = s.bootCount ?: return null
        if (bootNow != answerBoot && clock.wallMs() < s.wallHighWaterMs - WALL_ROLLBACK_TOLERANCE_MS) {
            return null // M3: rebooted and the clock was set back: expired until the next hub contact
        }
        val raw = when {
            bootNow == answerBoot -> {
                val r = (hubDate - verified) + (clock.elapsedMs() - received)
                if (r < -NEGATIVE_TOLERANCE_MS) return null
                r
            }
            s.anchorBoot == bootNow && s.ageAtAnchorMs != null && s.elapsedAtAnchorMs != null ->
                s.ageAtAnchorMs + (clock.elapsedMs() - s.elapsedAtAnchorMs)
            else -> maxOf(effectiveWall(s, clock) - verified, s.ageHighWaterMs)
        }
        return maxOf(raw.coerceAtLeast(0), s.ageHighWaterMs)
    }

    /** After a reboot: the snapshot with an anchor for the current boot, or null if none is needed (NEW-2). */
    fun anchorFor(s: VisibilitySnapshot, clock: VisibilityClock): VisibilitySnapshot? {
        val verified = s.verifiedAtMs ?: return null
        val bootNow = clock.bootCount() ?: return null
        if (s.bootCount == null || bootNow == s.bootCount || s.anchorBoot == bootNow) return null
        return s.copy(
            anchorBoot = bootNow,
            ageAtAnchorMs = maxOf(effectiveWall(s, clock) - verified, s.ageHighWaterMs).coerceAtLeast(0),
            elapsedAtAnchorMs = clock.elapsedMs(),
        )
    }

    fun isExpired(s: VisibilitySnapshot, clock: VisibilityClock): Boolean {
        if (s.hubExpired) return true
        val window = windowMs(s) ?: return true
        val age = ageMs(s, clock) ?: return true
        return age > window
    }

    /** Milliseconds until [isExpired] turns true, or null if it already is. */
    fun msUntilExpiry(s: VisibilitySnapshot, clock: VisibilityClock): Long? {
        if (isExpired(s, clock)) return null
        return windowMs(s)!! - ageMs(s, clock)!! + 1
    }

    fun revocationState(s: VisibilitySnapshot, track: RevocationTrack): RevocationState {
        val synced = track.syncedSeq
        // Contract: `next_seq` is the highest seq applied, so a caught-up cursor equals the hub's `revoke_seq`.
        // A cursor *above* it means the hub rolled back (final review M1): not covered, so blocked until a sync
        // that resets (`next_seq < since`).
        val covered = synced != null && (s.revokeSeq == null || synced == s.revokeSeq)
        return when {
            track.syncedGeneration == track.generation && covered -> RevocationState.CURRENT
            // NEW-1: the previous generation was CURRENT and the new verification brings nothing to purge (its
            // revoke_seq equals the cursor): keep rendering while the re-sync runs. Never with a hub expiry.
            track.carried && covered && s.revokeSeq != null && !s.hubExpired -> RevocationState.CURRENT
            track.syncedGeneration == track.generation -> RevocationState.FAILED // synced, but behind the hub's seq
            track.failedGeneration == track.generation -> RevocationState.FAILED
            else -> RevocationState.PENDING
        }
    }

    fun status(
        s: VisibilitySnapshot,
        clock: VisibilityClock,
        track: RevocationTrack = RevocationTrack.Synced,
        awaitingReverify: Boolean = false,
    ): VisibilityStatus {
        val expired = isExpired(s, clock)
        return VisibilityStatus(
            loaded = true,
            expired = expired,
            policy = s.policy,
            windowS = windowMs(s)?.div(1000),
            lastVerifiedAtMs = s.verifiedAtMs,
            revocations = revocationState(s, track),
            reverifying = awaitingReverify && expired,
        )
    }

    /** Maps a hub answer received now. Unparseable or missing fields fail closed. */
    fun fromHub(answer: HubVisibility, clock: VisibilityClock): VisibilitySnapshot {
        val info = answer.info
        return VisibilitySnapshot(
            policy = VisibilityPolicy.fromWire(info.policy),
            windowS = info.windowS?.takeIf { it > 0 },
            verifiedAtMs = info.verifiedAt?.let(::parseUtcMs),
            hubExpired = info.expired,
            revokeSeq = info.revokeSeq,
            hubDateMs = answer.hubDateMs,
            receivedElapsedMs = clock.elapsedMs(),
            bootCount = clock.bootCount(),
        )
    }

    fun parseUtcMs(rfc3339: String): Long? = try {
        Instant.parse(rfc3339).toEpochMilli()
    } catch (_: DateTimeParseException) {
        try {
            OffsetDateTime.parse(rfc3339).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}

/**
 * Revocation bookkeeping for one process. [generation] increases with every new hub verification; content is shown
 * only once a revocation sync that *started* in the current generation has succeeded.
 */
data class RevocationTrack(
    val generation: Long = 0,
    val syncedGeneration: Long? = null,
    /** Last persisted cursor reached by a successful sync (kept across generations). */
    val syncedSeq: Long? = null,
    val failedGeneration: Long? = null,
    /** The generation before this one was CURRENT when this one started (NEW-1 carry-over). */
    val carried: Boolean = false,
) {
    companion object {
        /** For pure tests of the time rules. */
        val Synced = RevocationTrack(generation = 0, syncedGeneration = 0, syncedSeq = Long.MAX_VALUE)
    }
}
