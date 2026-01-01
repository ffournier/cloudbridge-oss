// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.data.NotPairedException
import app.cloudbridge.android.core.network.HubApi
import app.cloudbridge.android.core.network.HubVisibility
import app.cloudbridge.android.core.network.VisibilityExpiredException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * Source of truth for "may cached photo content be shown right now" (docs/api-reference.md §5b).
 *
 * - The snapshot is persisted, so the rule holds offline and after a restart.
 * - The age is monotonic, with a boot anchor after a reboot (reviews M1 and NEW-2, see [VisibilityRules]).
 * - [status] re-evaluates at the expiry instant, at least every [maxTickMs], and on [reevaluate] (H2).
 * - Revocation generations (H1, NEW-1): a new generation starts only on a security-relevant change. When the previous
 *   generation was CURRENT and the change brings nothing to purge, rendering continues while the re-sync runs.
 * - Request sequencing (L7, NEW-5): the "started before the latest 423" check and the snapshot assignment are one
 *   atomic update.
 * - Nothing is shown until the startup wipe is complete (NEW-3, [markWipeComplete]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VisibilityRepository(
    private val store: VisibilityStore,
    private val api: () -> HubApi?,
    private val scope: CoroutineScope,
    private val clock: VisibilityClock,
    private val maxTickMs: Long = 30_000,
    wipeComplete: Boolean = false,
) {
    private val _snapshot = MutableStateFlow<VisibilitySnapshot?>(null)
    val snapshot: StateFlow<VisibilitySnapshot?> = _snapshot.asStateFlow()

    /**
     * The hub's policy as last received (persisted with the snapshot, so it survives restarts and reboots). For
     * DISPLAY ONLY: it never unlocks content; [status] and [isBlockedNow] alone decide that.
     */
    val lastKnownPolicy: StateFlow<VisibilityPolicy?> = _snapshot
        .map { it?.policy }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, null)

    private val _hubStepUpKey = MutableStateFlow<HubStepUpKey>(HubStepUpKey.Unknown)

    /** What the hub said about this device's step-up key in the last `GET /visibility` (hub 0.2.2+). */
    val hubStepUpKey: StateFlow<HubStepUpKey> = _hubStepUpKey.asStateFlow()

    private val _track = MutableStateFlow(RevocationTrack())
    private val _awaitingReverify = MutableStateFlow(false)
    private val _wipeReady = MutableStateFlow(wipeComplete)
    private val _wipeFailed = MutableStateFlow(false)
    private val tick = MutableStateFlow(0L)
    private val writeLock = Mutex()
    private val requestSeq = AtomicLong(0)
    @Volatile private var lastExpiryMark = 0L

    private data class Inputs(val s: VisibilitySnapshot?, val track: RevocationTrack, val reverify: Boolean, val wipe: Boolean)

    private val wipeState = combine(_wipeReady, _wipeFailed) { ready, failed -> if (ready) 1 else if (failed) -1 else 0 }

    val status: StateFlow<VisibilityStatus> =
        combine(_snapshot, _track, _awaitingReverify, wipeState, tick) { s, t, r, w, _ -> Inputs(s, t, r, w == 1) to (w == -1) }
            .transformLatest { (inputs, wipeFailed) ->
                val (s, track, reverify, wipe) = inputs
                if (s == null || !wipe) {
                    emit(VisibilityStatus.Loading.copy(wipeFailed = wipeFailed))
                    return@transformLatest
                }
                VisibilityRules.anchorFor(s, clock)?.let { anchored ->
                    persistIfCurrent(s, anchored) // restarts this flow with the anchored snapshot
                }
                while (true) {
                    val st = VisibilityRules.status(s, clock, track, reverify)
                    emit(st)
                    if (!st.expired && reverify) _awaitingReverify.value = false
                    recordHighWater(s)
                    val wait = VisibilityRules.msUntilExpiry(s, clock) ?: break
                    delay(wait.coerceIn(1, maxTickMs))
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, VisibilityStatus.Loading)

    init {
        scope.launch {
            val loaded = runCatching { store.load() }.getOrDefault(VisibilitySnapshot.Unknown)
            _snapshot.update { current -> current ?: loaded }
        }
    }

    /** The startup wipe verifiably completed (NEW-3); content may be considered from now on. */
    fun markWipeComplete() {
        _wipeReady.value = true
    }

    /** The startup wipe failed repeatedly in this session (L2): content stays blocked and the UI says so. */
    fun markWipeFailed() {
        _wipeFailed.value = true
    }

    /**
     * Final review M2: back in the foreground after more than [WARM_RESUME_RESYNC_MS] in the background. Opens a new
     * generation without carry-over, so Photos shows Checking until `syncRevocations()` succeeds (offline: "can't be
     * confirmed", exactly like a cold start).
     */
    fun onForeground(backgroundedForMs: Long) {
        if (backgroundedForMs > WARM_RESUME_RESYNC_MS) {
            _track.update { RevocationTrack(generation = it.generation + 1, syncedGeneration = it.syncedGeneration, syncedSeq = it.syncedSeq) }
        }
        reevaluate()
    }

    /** Forces a re-evaluation now (H2). Cheap; safe from any thread. */
    fun reevaluate() {
        tick.update { it + 1 }
    }

    /** Synchronous check for render-time gates: same rule as [status], evaluated against the clock right now. */
    fun isBlockedNow(): Boolean {
        if (!_wipeReady.value) return true
        val s = _snapshot.value ?: return true
        return VisibilityRules.status(s, clock, _track.value).contentBlocked
    }

    fun revocationGeneration(): Long = _track.value.generation

    fun onRevocationsSynced(cursor: Long, startedInGeneration: Long) {
        _track.update {
            if (it.generation == startedInGeneration) {
                it.copy(syncedGeneration = startedInGeneration, syncedSeq = cursor)
            } else {
                // A sync from an older generation still advances the known cursor (never backwards).
                it.copy(syncedSeq = maxOf(cursor, it.syncedSeq ?: cursor))
            }
        }
    }

    fun onRevocationsFailed(startedInGeneration: Long) {
        _track.update {
            if (it.generation == startedInGeneration && it.syncedGeneration != startedInGeneration) {
                // Final review M1: a failed re-sync is FAILED, never carried over as CURRENT.
                it.copy(failedGeneration = startedInGeneration, carried = false)
            } else {
                it
            }
        }
    }

    /** `GET /api/v1/visibility`. Network failures keep the cached snapshot and are rethrown. */
    suspend fun refresh(): VisibilitySnapshot {
        val hub = api() ?: throw NotPairedException()
        val started = requestSeq.incrementAndGet()
        val answer = try {
            hub.visibility()
        } catch (e: VisibilityExpiredException) {
            markExpired()
            throw e
        }
        // Only GET /visibility describes this device's key; the PUT answer doesn't, so it never overwrites it.
        _hubStepUpKey.value = HubStepUpKey.from(answer.info)
        return apply(answer, started)
    }

    /**
     * Applies a hub answer. [startedSeq] is the request sequence captured before the request was sent.
     * - The 423 check and the assignment happen in one atomic update (NEW-5).
     * - A new revocation generation starts only if something security-relevant changed (NEW-1).
     */
    suspend fun apply(answer: HubVisibility, startedSeq: Long): VisibilitySnapshot = writeLock.withLock {
        val fresh = VisibilityRules.fromHub(answer, clock)
        var previous: VisibilitySnapshot? = null
        val next = _snapshot.updateAndGet { cur ->
            previous = cur
            val expiredMarked = if (startedSeq < lastExpiryMark) fresh.copy(hubExpired = true) else fresh
            // Hub contact re-anchors the wall-clock high-water mark on the hub's own clock (M3).
            val base = expiredMarked.copy(wallHighWaterMs = answer.hubDateMs ?: maxOf(cur?.wallHighWaterMs ?: 0, clock.wallMs()))
            // Same verification: the age continues, so keep its high-water mark.
            if (base.sameVerification(cur)) base.copy(ageHighWaterMs = cur!!.ageHighWaterMs) else base
        }!!
        val oldTrack = _track.value
        if (next.securityRelevantChange(previous, oldTrack.syncedSeq)) {
            val wasCurrent = previous?.let { VisibilityRules.revocationState(it, oldTrack) } == RevocationState.CURRENT
            _track.value = RevocationTrack(
                generation = oldTrack.generation + 1,
                syncedGeneration = oldTrack.syncedGeneration,
                syncedSeq = oldTrack.syncedSeq,
                carried = wasCurrent,
            )
        }
        store.save(next)
        next
    }

    /** The current hub window, fetched fresh (used to decide whether a change is relaxing). */
    suspend fun freshWindowS(): Long? {
        val s = refresh()
        return VisibilityRules.windowMs(s)?.div(1000)
    }

    suspend fun challenge(): String = (api() ?: throw NotPairedException()).visibilityChallenge().nonce

    /** `PUT /api/v1/visibility/policy`. [nonce]/[signature] only for relaxing; the caller has done the step-up. */
    suspend fun setPolicy(policy: VisibilityPolicy, extendedConsent: Boolean, nonce: String?, signature: String?): VisibilitySnapshot {
        val hub = api() ?: throw NotPairedException()
        val started = requestSeq.incrementAndGet()
        val answer = hub.setVisibilityPolicy(policy.wire, extendedConsent, nonce, signature)
        // Relaxing clears the hub's verified_at: show "Re-verifying with your Mac…" until the next sweep.
        if (nonce != null) _awaitingReverify.value = true
        return apply(answer, started)
    }

    /** A `423` was seen. Non-suspending: called from OkHttp threads. */
    fun markExpired() {
        lastExpiryMark = requestSeq.incrementAndGet()
        _snapshot.update { (it ?: VisibilitySnapshot.Unknown).copy(hubExpired = true) }
        scope.launch {
            writeLock.withLock { runCatching { store.save(_snapshot.value ?: VisibilitySnapshot(hubExpired = true)) } }
        }
    }

    /** Unpair or a different hub: forget the snapshot and the cursor (blocked until the next verification). */
    suspend fun reset() {
        writeLock.withLock {
            _track.update { RevocationTrack(generation = it.generation + 1) }
            _snapshot.value = VisibilitySnapshot.Unknown
            _awaitingReverify.value = false
            _hubStepUpKey.value = HubStepUpKey.Unknown
            store.clear()
        }
    }

    /** Replaces [expected] by [next] if it is still the current snapshot, and persists it. */
    private fun persistIfCurrent(expected: VisibilitySnapshot, next: VisibilitySnapshot) {
        scope.launch {
            writeLock.withLock {
                if (_snapshot.compareAndSet(expected, next)) runCatching { store.save(next) }
            }
        }
    }

    /**
     * Persists the age high-water mark and the wall-clock high-water mark (M3) in [HIGH_WATER_STEP_MS] steps, so
     * neither can go backwards across a reboot.
     */
    private fun recordHighWater(s: VisibilitySnapshot) {
        val age = VisibilityRules.ageMs(s, clock)
        val wall = clock.wallMs()
        val ageGrew = age != null && age >= s.ageHighWaterMs + HIGH_WATER_STEP_MS
        val wallGrew = wall >= s.wallHighWaterMs + HIGH_WATER_STEP_MS
        if (!ageGrew && !wallGrew) return
        scope.launch {
            writeLock.withLock {
                val cur = _snapshot.value ?: return@withLock
                if (!cur.sameVerification(s) || cur.hubDateMs != s.hubDateMs) return@withLock
                val next = cur.copy(
                    ageHighWaterMs = if (age != null && age > cur.ageHighWaterMs) age else cur.ageHighWaterMs,
                    wallHighWaterMs = maxOf(cur.wallHighWaterMs, wall),
                )
                if (next == cur) return@withLock
                _snapshot.value = next
                runCatching { store.save(next) }
            }
        }
    }

    companion object {
        const val HIGH_WATER_STEP_MS = 60_000L

        /** Final review M2: a background stay longer than this requires a fresh revocation sync on resume. */
        const val WARM_RESUME_RESYNC_MS = 30_000L
    }
}
