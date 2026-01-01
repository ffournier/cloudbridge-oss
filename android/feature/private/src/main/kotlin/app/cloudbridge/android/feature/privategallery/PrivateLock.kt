// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Why the Hidden album locked again. */
enum class RelockReason {
    /** The app left the foreground (ProcessLifecycleOwner ON_STOP), including the phone being locked. */
    BACKGROUND,
    /** The screen turned off (ACTION_SCREEN_OFF). */
    SCREEN_OFF,
    /** The hosting activity entered split-screen / multi-window or picture-in-picture. */
    WINDOW_MODE,
    /** The hosting activity paused (another window took focus) outside a biometric unlock. */
    PAUSED,
    /** The user left the section (back, another tab, the composable left composition). */
    LEFT_SECTION,
    /** No interaction for [PrivateLock.idleTimeoutMs]. */
    IDLE,
    /** The session reached its absolute lifetime ([PrivateLock.maxSessionMs]). */
    EXPIRED,
    /** The hub refused the session (401/423/503 connector_offline/403): see [PrivateDenial]. */
    HUB_DENIED,
    MANUAL,
}

/**
 * Lock state machine for the Hidden album. Pure Kotlin so it can be tested on the JVM.
 *
 * - Starts locked; only [onAuthenticated] (a hub session opened with a fresh biometric signature) unlocks it.
 * - Relocks on background, screen off, leaving the section, idle, absolute expiry, a hub denial, or on demand.
 * - Every relock calls [onRelock] synchronously, before [unlocked] turns false, so the caller drops private state
 *   before any observer can react.
 *
 * The clock must be monotonic (`SystemClock.elapsedRealtime`), so changing the wall clock cannot extend a session.
 * Limits never exceed the hub's (§5a: idle 300 s sliding, absolute 900 s); the hub enforces them independently.
 */
class PrivateLock(
    private val clock: () -> Long,
    val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
    val maxSessionMs: Long = MAX_SESSION_MS,
) {
    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    private var lastInteraction = 0L
    private var openedAt = 0L
    private val lockEvents = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Incremented by EVERY lock event, including those that arrive while already locked (review M2). An unlock
     * captures it before the biometric prompt; if it changed by the time the hub session arrives, a lock event
     * (ON_STOP, screen off, leaving…) happened during the exchange and the session must be discarded.
     */
    val epoch: Long get() = lockEvents.get()

    /** Called on every relock, before [unlocked] turns false. */
    var onRelock: (RelockReason) -> Unit = {}

    @Synchronized
    fun onAuthenticated() {
        val now = clock()
        lastInteraction = now
        openedAt = now
        _unlocked.value = true
    }

    /**
     * Unlocks only if no lock event happened since [expectedEpoch] was read (review M2). Returns false (and stays
     * locked) otherwise.
     */
    @Synchronized
    fun authenticateIfEpoch(expectedEpoch: Long): Boolean {
        if (lockEvents.get() != expectedEpoch) return false
        onAuthenticated()
        return true
    }

    /** A touch, or private traffic the user caused (paging, video playback). Never extends [maxSessionMs]. */
    @Synchronized
    fun onInteraction() {
        if (_unlocked.value) lastInteraction = clock()
    }

    /** Relocks if the idle or absolute limit has passed; returns true if it relocked. Call periodically. */
    @Synchronized
    fun checkTimeouts(): Boolean {
        if (!_unlocked.value) return false
        val now = clock()
        when {
            now - openedAt >= maxSessionMs -> relock(RelockReason.EXPIRED)
            now - lastInteraction >= idleTimeoutMs -> relock(RelockReason.IDLE)
            else -> return false
        }
        return true
    }

    @Synchronized
    fun onBackground() = relock(RelockReason.BACKGROUND)

    @Synchronized
    fun onScreenOff() = relock(RelockReason.SCREEN_OFF)

    @Synchronized
    fun onWindowMode() = relock(RelockReason.WINDOW_MODE)

    @Synchronized
    fun onPause() = relock(RelockReason.PAUSED)

    @Synchronized
    fun onLeave() = relock(RelockReason.LEFT_SECTION)

    @Synchronized
    fun onHubDenied() = relock(RelockReason.HUB_DENIED)

    @Synchronized
    fun lockNow() = relock(RelockReason.MANUAL)

    private fun relock(reason: RelockReason) {
        lockEvents.incrementAndGet()
        if (!_unlocked.value) return
        // Clear first, then flip the flag, so no observer of `unlocked == false` can still see private state.
        onRelock(reason)
        _unlocked.value = false
    }

    companion object {
        const val IDLE_TIMEOUT_MS = 300_000L
        const val MAX_SESSION_MS = 900_000L
    }
}

/** Events of the hosting activity (review L5), kept free of Android types so the policy is unit-tested. */
enum class HostEvent { PAUSE, RESUME, STOP, MULTI_WINDOW, PICTURE_IN_PICTURE }

object PrivateHostPolicy {
    /**
     * Locks on the activity's own ON_PAUSE and ON_STOP (ProcessLifecycleOwner's ON_STOP arrives ~700 ms late and
     * misses multi-window) and on entering multi-window or picture-in-picture. The one exception: ON_PAUSE while a
     * biometric unlock is in flight ([unlockInFlight]) is ignored, because BiometricPrompt itself pauses the activity
     * on some devices; a real departure during the prompt still produces ON_STOP, which locks and (through the
     * epoch) discards the pending session. Returns true if the event is a lock event.
     */
    fun onHostEvent(lock: PrivateLock, event: HostEvent, unlockInFlight: Boolean = false): Boolean = when (event) {
        HostEvent.STOP -> { lock.onBackground(); true }
        HostEvent.PAUSE -> if (unlockInFlight) false else { lock.onPause(); true }
        HostEvent.MULTI_WINDOW, HostEvent.PICTURE_IN_PICTURE -> { lock.onWindowMode(); true }
        HostEvent.RESUME -> false
    }
}

/** System events that lock the gallery, kept free of Android types so they are unit-tested. */
object PrivateSystemEvents {
    const val ACTION_SCREEN_OFF = "android.intent.action.SCREEN_OFF"

    /** Maps a broadcast action to a relock; returns true if it locked (or would have, while unlocked). */
    fun onBroadcast(lock: PrivateLock, action: String?): Boolean {
        if (action != ACTION_SCREEN_OFF) return false
        lock.onScreenOff()
        return true
    }
}
