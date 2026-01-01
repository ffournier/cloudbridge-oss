// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateLockTest {
    private var now = 1_000L
    private val relocks = mutableListOf<RelockReason>()
    private var stateSeenDuringRelock: Boolean? = null
    private val lock = PrivateLock(clock = { now }).also { l ->
        l.onRelock = { reason ->
            relocks += reason
            stateSeenDuringRelock = l.unlocked.value
        }
    }

    @Test
    fun limitsNeverExceedTheHubs() {
        assertTrue(PrivateLock.IDLE_TIMEOUT_MS <= 300_000L)
        assertTrue(PrivateLock.MAX_SESSION_MS <= 900_000L)
    }

    @Test
    fun startsLockedAndOnlyAuthenticationUnlocks() {
        assertFalse(lock.unlocked.value)
        lock.onInteraction()
        assertFalse(lock.checkTimeouts())
        assertFalse(lock.unlocked.value)
        lock.onAuthenticated()
        assertTrue(lock.unlocked.value)
    }

    @Test
    fun lockOnStop() {
        lock.onAuthenticated()
        lock.onBackground()
        assertFalse(lock.unlocked.value)
        assertEquals(listOf(RelockReason.BACKGROUND), relocks)
    }

    @Test
    fun lockOnScreenOffBroadcast() {
        lock.onAuthenticated()
        assertFalse(PrivateSystemEvents.onBroadcast(lock, "android.intent.action.SCREEN_ON"))
        assertFalse(PrivateSystemEvents.onBroadcast(lock, null))
        assertTrue(lock.unlocked.value)
        assertTrue(PrivateSystemEvents.onBroadcast(lock, "android.intent.action.SCREEN_OFF"))
        assertFalse(lock.unlocked.value)
        assertEquals(listOf(RelockReason.SCREEN_OFF), relocks)
    }

    @Test
    fun lockOnLeavingTheSection() {
        lock.onAuthenticated()
        lock.onLeave()
        assertFalse(lock.unlocked.value)
        assertEquals(listOf(RelockReason.LEFT_SECTION), relocks)
    }

    @Test
    fun idleTimeoutRelocks() {
        lock.onAuthenticated()
        now += PrivateLock.IDLE_TIMEOUT_MS - 1
        assertFalse(lock.checkTimeouts())
        now += 1
        assertTrue(lock.checkTimeouts())
        assertEquals(listOf(RelockReason.IDLE), relocks)
    }

    @Test
    fun interactionSlidesIdleButNeverTheAbsoluteLimit() {
        lock.onAuthenticated()
        repeat(20) {
            now += 60_000
            lock.onInteraction()
            if (lock.checkTimeouts()) return@repeat
        }
        assertEquals(listOf(RelockReason.EXPIRED), relocks)
        assertFalse(lock.unlocked.value)
    }

    @Test
    fun absoluteExpiryAtFifteenMinutes() {
        lock.onAuthenticated()
        now += PrivateLock.MAX_SESSION_MS - 1
        lock.onInteraction()
        assertFalse(lock.checkTimeouts())
        now += 1
        assertTrue(lock.checkTimeouts())
        assertEquals(listOf(RelockReason.EXPIRED), relocks)
    }

    @Test
    fun hubDenialRelocks() {
        lock.onAuthenticated()
        lock.onHubDenied()
        assertEquals(listOf(RelockReason.HUB_DENIED), relocks)
    }

    @Test
    fun relockClearsBeforeFlagFlipsAndFiresOnce() {
        lock.onAuthenticated()
        lock.onBackground()
        assertEquals("onRelock must run while still unlocked, before observers see false", true, stateSeenDuringRelock)
        lock.onBackground()
        lock.onScreenOff()
        lock.onLeave()
        assertFalse(lock.checkTimeouts())
        assertEquals(1, relocks.size)
    }

    @Test
    fun everyEntryNeedsAFreshAuthentication() {
        lock.onAuthenticated()
        lock.onLeave()
        now += 1
        lock.onInteraction() // touching the lock screen must not unlock
        assertFalse(lock.unlocked.value)
        lock.onAuthenticated()
        assertTrue(lock.unlocked.value)
    }

    @Test
    fun everyLockEventAdvancesTheEpochEvenWhileLocked() {
        val e0 = lock.epoch
        lock.onBackground()
        lock.onScreenOff()
        lock.onLeave()
        lock.onWindowMode()
        assertEquals(e0 + 4, lock.epoch)
        assertFalse("stale epoch refused", lock.authenticateIfEpoch(e0))
        assertFalse(lock.unlocked.value)
        assertTrue(lock.authenticateIfEpoch(lock.epoch))
        assertTrue(lock.unlocked.value)
    }

    @Test
    fun manualLock() {
        lock.onAuthenticated()
        lock.lockNow()
        assertEquals(listOf(RelockReason.MANUAL), relocks)
    }
}
