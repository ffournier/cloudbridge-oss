// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Everything private that exists for one unlocked session. [close] must drop all of it (memory only). */
interface PrivateSessionHandle {
    val grant: PrivateSessionGrant
    fun close()
}

/**
 * Orchestrates the Hidden album's session lifecycle (pure Kotlin, unit-tested):
 *
 * - the only path to an unlocked state is [unlock] with a [PrivateSessionOpener] that returned a hub session opened
 *   by a fresh biometric step-up signature;
 * - every lock (any [RelockReason]) synchronously revokes the grant (content calls then fail without a request),
 *   closes the session handle (memory cache, paging, player), and then asks the hub to delete the session (best
 *   effort, on [closeScope], which outlives the section);
 * - a hub denial reported by the content client locks at once.
 */
class PrivateController<H : PrivateSessionHandle>(
    clock: () -> Long,
    private val closeScope: CoroutineScope,
    private val authApi: () -> PrivateAuthApi?,
    private val newSession: (grant: PrivateSessionGrant, onDenied: (PrivateDenial) -> Unit) -> H,
    idleTimeoutMs: Long = PrivateLock.IDLE_TIMEOUT_MS,
    maxSessionMs: Long = PrivateLock.MAX_SESSION_MS,
) {
    val lock = PrivateLock(clock, idleTimeoutMs, maxSessionMs)

    private val _session = MutableStateFlow<H?>(null)
    val session: StateFlow<H?> = _session.asStateFlow()

    private val _lastRelock = MutableStateFlow<RelockReason?>(null)
    val lastRelock: StateFlow<RelockReason?> = _lastRelock.asStateFlow()

    @Volatile
    var lastDenial: PrivateDenial? = null
        private set

    @Volatile
    private var disposed = false

    init {
        lock.onRelock = { reason ->
            _lastRelock.value = reason
            dropSession()
        }
    }

    /**
     * Runs the step-up exchange. On success the session becomes current and the lock opens; a session that arrives
     * after the section was left (or a second one) is closed on the hub immediately.
     */
    suspend fun unlock(opener: PrivateSessionOpener): UnlockResult {
        if (disposed) return UnlockResult.Refused("The Hidden album was closed.")
        val epoch = lock.epoch // captured before the prompt (review M2)
        inFlight.incrementAndGet()
        val result = try {
            opener.open()
        } finally {
            inFlight.decrementAndGet()
        }
        if (result !is UnlockResult.Opened) return result
        val grant = result.grant
        // Lock ordering: the lock's monitor and this controller's monitor are never held together here (a relock
        // takes the lock's monitor and then ours in dropSession).
        val handle = if (disposed || lock.epoch != epoch) null else runCatching { newSession(grant) { onDenied(it) } }.getOrNull()
        // Opens the lock only if no lock event happened since the prompt started.
        val opened = handle != null && lock.authenticateIfEpoch(epoch)
        val accepted = opened && synchronized(this) {
            // A lock event between authenticateIfEpoch and here changes the epoch (and has already relocked).
            if (disposed || _session.value != null || lock.epoch != epoch) {
                false
            } else {
                lastDenial = null
                _session.value = handle
                true
            }
        }
        if (!accepted) {
            if (opened) lock.lockNow() // never leave the lock open without a session
            handle?.let { runCatching { it.close() } }
            closeOnHub(grant)
            return UnlockResult.Refused(
                if (lock.epoch != epoch) "Locked while confirming. Unlock again." else "Couldn't open hidden photos. Try again.",
            )
        }
        return result
    }

    private val inFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /** True while a step-up exchange (BiometricPrompt + hub) is running. */
    val unlockInFlight: Boolean get() = inFlight.get() > 0

    /** Hosting-activity events; ON_PAUSE is ignored only while [unlockInFlight]. */
    fun onHostEvent(event: HostEvent): Boolean = PrivateHostPolicy.onHostEvent(lock, event, unlockInFlight)

    fun onInteraction() = lock.onInteraction()

    fun checkTimeouts(): Boolean = lock.checkTimeouts()

    /** The section is gone for good (composable disposed, ViewModel cleared). */
    fun dispose() {
        disposed = true
        lock.onLeave()
        dropSession()
    }

    private fun onDenied(denial: PrivateDenial) {
        lastDenial = denial
        lock.onHubDenied()
    }

    private fun dropSession() {
        val s = synchronized(this) { _session.value.also { _session.value = null } } ?: return
        s.grant.revoke()
        runCatching { s.close() }
        closeOnHub(s.grant)
    }

    private fun closeOnHub(grant: PrivateSessionGrant) {
        grant.revoke()
        val api = authApi() ?: return
        closeScope.launch { api.closeSession(grant) }
    }
}
