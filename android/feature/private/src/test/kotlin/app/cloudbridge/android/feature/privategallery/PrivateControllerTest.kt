// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session lifecycle: step-up is the only way in; every lock revokes the grant, clears every private object and
 * deletes the hub session. Fakes only (no Android, no network).
 */
class PrivateControllerTest {
    private var now = 0L
    private val nonce = "C".repeat(43)

    private class FakeAuth : PrivateAuthApi {
        var challenges = 0
        var opened = mutableListOf<ByteArray>()
        val closed = mutableListOf<PrivateSessionGrant>()
        var refuse: Exception? = null
        override suspend fun challenge(): PrivateChallenge {
            challenges++
            return PrivateChallenge("C".repeat(43))
        }
        override suspend fun openSession(challenge: PrivateChallenge, signatureDer: ByteArray): PrivateSessionGrant {
            refuse?.let { throw it }
            opened += signatureDer.copyOf()
            return TestGrants.grant()
        }
        override suspend fun closeSession(grant: PrivateSessionGrant) {
            grant.revoke()
            closed += grant
        }
    }

    /** Stands in for the image cache + paging + player of a real session. */
    private class FakeHandle(override val grant: PrivateSessionGrant, val onDenied: (PrivateDenial) -> Unit) : PrivateSessionHandle {
        val memoryCache = mutableMapOf("thumb" to ByteArray(8) { 7 })
        var closed = false
        override fun close() {
            memoryCache.values.forEach { it.fill(0) }
            memoryCache.clear()
            closed = true
        }
    }

    private val auth = FakeAuth()
    private val handles = mutableListOf<FakeHandle>()
    private val controller = PrivateController(
        clock = { now },
        closeScope = CoroutineScope(Dispatchers.Unconfined),
        authApi = { auth },
        newSession = { g, onDenied -> FakeHandle(g, onDenied).also { handles += it } },
    )
    private val signed = mutableListOf<ByteArray>()
    private fun opener(sign: Boolean = true) = PrivateSessionOpener(auth, "client123") { payload ->
        signed += payload
        if (sign) byteArrayOf(0x30, 1, 2) else null
    }

    @Test
    fun lockedUntilAStepUpSessionOpens() = runTest {
        assertNull(controller.session.value)
        assertFalse(controller.lock.unlocked.value)
        controller.onInteraction()
        assertNull(controller.session.value)
        val r = controller.unlock(opener())
        assertTrue(r is UnlockResult.Opened)
        assertArrayEquals("cloudbridge-private:v1:client123:$nonce".toByteArray(), signed.single())
        assertArrayEquals(byteArrayOf(0x30, 1, 2), auth.opened.single())
        assertSame(handles.single(), controller.session.value)
        assertTrue(controller.lock.unlocked.value)
    }

    @Test
    fun cancelledBiometricNeverOpensASession() = runTest {
        assertEquals(UnlockResult.Cancelled, controller.unlock(opener(sign = false)))
        assertTrue(auth.opened.isEmpty())
        assertNull(controller.session.value)
        assertFalse(controller.lock.unlocked.value)
    }

    @Test
    fun hubRefusalKeepsTheGalleryLocked() = runTest {
        auth.refuse = PrivateDeniedException(PrivateDenial.VISIBILITY_UNVERIFIED)
        val r = controller.unlock(opener())
        assertTrue(r is UnlockResult.Refused)
        assertNull(controller.session.value)
        assertTrue(handles.isEmpty())
    }

    private suspend fun lockWith(reason: RelockReason, act: () -> Unit) {
        controller.unlock(opener())
        val h = handles.last()
        act()
        assertNull(controller.session.value)
        assertFalse(controller.lock.unlocked.value)
        assertEquals(reason, controller.lastRelock.value)
        assertTrue("cache cleared on lock", h.closed && h.memoryCache.isEmpty())
        assertTrue("grant revoked locally", h.grant.revoked)
        assertSame("hub session deleted", h.grant, auth.closed.last())
    }

    @Test fun lockOnStopClearsEverything() = runTest { lockWith(RelockReason.BACKGROUND) { controller.lock.onBackground() } }

    @Test fun lockOnScreenOffClearsEverything() = runTest {
        lockWith(RelockReason.SCREEN_OFF) { PrivateSystemEvents.onBroadcast(controller.lock, PrivateSystemEvents.ACTION_SCREEN_OFF) }
    }

    @Test fun lockOnLeaveClearsEverything() = runTest { lockWith(RelockReason.LEFT_SECTION) { controller.lock.onLeave() } }

    @Test fun idleClearsEverything() = runTest {
        lockWith(RelockReason.IDLE) { now += PrivateLock.IDLE_TIMEOUT_MS; controller.checkTimeouts() }
    }

    @Test fun absoluteExpiryClearsEverything() = runTest {
        lockWith(RelockReason.EXPIRED) {
            repeat(4) { now += 240_000; controller.onInteraction(); controller.checkTimeouts() }
        }
    }

    @Test fun hubDenialFromTheContentClientLocks() = runTest {
        lockWith(RelockReason.HUB_DENIED) { handles.last().onDenied(PrivateDenial.MAC_OFFLINE) }
        assertEquals(PrivateDenial.MAC_OFFLINE, controller.lastDenial)
    }

    @Test
    fun everyEntryNeedsAFreshChallengeAndSignature() = runTest {
        controller.unlock(opener())
        controller.lock.onLeave()
        controller.unlock(opener())
        assertEquals(2, auth.challenges)
        assertEquals(2, signed.size)
        assertEquals(2, handles.size)
        assertTrue(handles[0].closed && !handles[1].closed)
    }

    @Test
    fun disposeDuringUnlockClosesTheLateSessionOnTheHub() = runTest {
        controller.dispose()
        val r = controller.unlock(opener())
        assertTrue(r is UnlockResult.Refused)
        assertTrue(handles.isEmpty())
        assertNull(controller.session.value)
    }

    /** Review M2: a lock event that arrives while the prompt / hub exchange is in flight is never lost. */
    private suspend fun lockEventDuringUnlock(event: () -> Unit) {
        val opener = PrivateSessionOpener(auth, "client123") { payload ->
            signed += payload
            event() // e.g. the user pressed Home while BiometricPrompt was up
            byteArrayOf(0x30, 1, 2)
        }
        val r = controller.unlock(opener)
        assertTrue(r is UnlockResult.Refused)
        assertNull("no session after a lock event during unlock", controller.session.value)
        assertFalse(controller.lock.unlocked.value)
        assertTrue("the late hub session was handed out (then dropped)", auth.opened.size == 1)
        assertEquals("DELETE sent for the late session", 1, auth.closed.size)
        assertTrue(auth.closed.single().revoked)
        assertTrue("no session objects were built", handles.isEmpty())
        // The next attempt works normally.
        assertTrue(controller.unlock(opener()) is UnlockResult.Opened)
    }

    @Test fun onStopDuringUnlockStaysLocked() = runTest { lockEventDuringUnlock { controller.lock.onBackground() } }

    @Test fun activityStopDuringUnlockStaysLocked() = runTest {
        lockEventDuringUnlock { PrivateHostPolicy.onHostEvent(controller.lock, HostEvent.STOP) }
    }

    @Test fun screenOffDuringUnlockStaysLocked() = runTest {
        lockEventDuringUnlock { PrivateSystemEvents.onBroadcast(controller.lock, PrivateSystemEvents.ACTION_SCREEN_OFF) }
    }

    @Test fun leaveDuringUnlockStaysLocked() = runTest { lockEventDuringUnlock { controller.lock.onLeave() } }

    @Test fun multiWindowDuringUnlockStaysLocked() = runTest {
        lockEventDuringUnlock { PrivateHostPolicy.onHostEvent(controller.lock, HostEvent.MULTI_WINDOW) }
    }

    @Test
    fun pauseDuringUnlockDoesNotLock() = runTest {
        // BiometricPrompt pauses the activity on some devices: ON_PAUSE must not kill the unlock.
        assertFalse(controller.unlockInFlight)
        val opener = PrivateSessionOpener(auth, "client123") {
            assertTrue("the exchange is marked in flight while the prompt shows", controller.unlockInFlight)
            assertFalse(controller.onHostEvent(HostEvent.PAUSE))
            assertFalse(controller.onHostEvent(HostEvent.RESUME))
            byteArrayOf(0x30)
        }
        assertTrue(controller.unlock(opener) is UnlockResult.Opened)
        assertTrue(controller.lock.unlocked.value)
        assertFalse(controller.unlockInFlight)
    }

    @Test
    fun pauseOutsideAnUnlockLocks() = runTest {
        lockWith(RelockReason.PAUSED) { assertTrue(controller.onHostEvent(HostEvent.PAUSE)) }
        // And the in-flight marker is cleared even when the exchange fails.
        auth.refuse = PrivateDeniedException(PrivateDenial.FORBIDDEN)
        controller.unlock(opener())
        assertFalse(controller.unlockInFlight)
    }

    @Test
    fun stopDuringUnlockStillLocksEvenThoughPauseIsIgnored() = runTest {
        lockEventDuringUnlock {
            assertFalse(controller.onHostEvent(HostEvent.PAUSE))
            assertTrue(controller.onHostEvent(HostEvent.STOP))
        }
    }

    @Test
    fun hostPolicyLocksAnOpenSession() = runTest {
        for ((event, reason) in listOf(
            HostEvent.PAUSE to RelockReason.PAUSED,
            HostEvent.STOP to RelockReason.BACKGROUND,
            HostEvent.MULTI_WINDOW to RelockReason.WINDOW_MODE,
            HostEvent.PICTURE_IN_PICTURE to RelockReason.WINDOW_MODE,
        )) {
            lockWith(reason) { assertTrue(PrivateHostPolicy.onHostEvent(controller.lock, event)) }
        }
    }

    @Test
    fun disposeLocksAndDeletesTheSession() = runTest {
        controller.unlock(opener())
        controller.dispose()
        assertTrue(handles.single().closed)
        assertEquals(1, auth.closed.size)
    }
}
