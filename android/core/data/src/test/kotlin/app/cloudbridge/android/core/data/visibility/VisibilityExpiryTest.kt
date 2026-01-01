// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.network.VisibilityExpiredException
import app.cloudbridge.android.core.network.model.VisibilityInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class VisibilityExpiryTest {

    private val v = 1_795_600_000_000L // synthetic verified_at

    /** Verified at [v], answer received with the hub Date = [v] at elapsed 50 s, boot 7. */
    private fun verified(policy: VisibilityPolicy, windowS: Long? = policy.windowS) = VisibilitySnapshot(
        policy = policy, windowS = windowS, verifiedAtMs = v, hubDateMs = v, receivedElapsedMs = 50_000L, bootCount = 7,
    )

    private fun clockAtVerification() = FakeClock(wall = v, elapsed = 50_000L, boot = 7)

    // --- pure rule ---

    @Test
    fun eachPolicy_expiresStrictlyAfterItsWindow_onTheMonotonicClock() {
        for (policy in VisibilityPolicy.entries) {
            val s = verified(policy)
            val c = clockAtVerification()
            val w = policy.windowS * 1000
            assertFalse("$policy fresh", VisibilityRules.isExpired(s, c))
            assertEquals(w + 1, VisibilityRules.msUntilExpiry(s, c))
            c.advance(w)
            assertFalse("$policy at the boundary", VisibilityRules.isExpired(s, c))
            c.advance(1)
            assertTrue("$policy one ms past", VisibilityRules.isExpired(s, c))
        }
        assertEquals(listOf(900L, 86_400L, 604_800L), VisibilityPolicy.entries.map { it.windowS })
    }

    @Test
    fun wallClockChanges_haveNoEffectWithinTheSameBoot() {
        val s = verified(VisibilityPolicy.STRICT)
        val c = clockAtVerification()
        c.elapsed += 900_001          // 15 min of real (monotonic) time, including deep sleep
        c.wall -= 86_400_000           // ...while someone sets the wall clock back a day
        assertTrue(VisibilityRules.isExpired(s, c))

        val c2 = clockAtVerification()
        c2.wall += 30L * 86_400_000    // wall clock jumps forward, but little real time passed
        c2.elapsed += 1_000
        assertFalse(VisibilityRules.isExpired(s, c2))
    }

    @Test
    fun afterReboot_anAnchorMakesTheAgeMonotonic_andImmuneToTheWallClock_NEW2() {
        val s = verified(VisibilityPolicy.STRICT).copy(ageHighWaterMs = 600_000) // 10 min seen before the reboot
        val c = FakeClock(wall = v + 60_000, elapsed = 5_000, boot = 8)          // rebooted, wall says only 1 min
        // Before the anchor is written the age is max(wall − verified, high-water): the high-water wins.
        assertEquals(600_000L, VisibilityRules.ageMs(s, c))
        val anchored = VisibilityRules.anchorFor(s, c)!!
        assertEquals(8, anchored.anchorBoot)
        assertEquals(600_000L, anchored.ageAtAnchorMs)
        assertEquals(5_000L, anchored.elapsedAtAnchorMs)
        assertNull("one anchor per boot", VisibilityRules.anchorFor(anchored, c))

        c.wall -= 30L * 86_400_000          // set the clock back a month after the reboot: no effect
        c.elapsed += 299_000                // ~5 min of real time
        assertEquals(899_000L, VisibilityRules.ageMs(anchored, c))
        assertFalse(VisibilityRules.isExpired(anchored, c))
        c.elapsed += 1_001
        assertTrue(VisibilityRules.isExpired(anchored, c))
        c.wall += 60L * 86_400_000          // and setting it forward changes nothing either
        assertEquals(900_001L, VisibilityRules.ageMs(anchored, c))
    }

    @Test
    fun afterReboot_aWallClockSetBehindItsHighWaterMark_isExpired_andTheAnchorUsesTheHighWater_M3() {
        // Last seen wall time 2 h after verification; the phone reboots and its clock now says 10 min after.
        val s = verified(VisibilityPolicy.EXTENDED).copy(wallHighWaterMs = v + 2 * 3_600_000L)
        val rolledBack = FakeClock(wall = v + 600_000, elapsed = 5_000, boot = 8)
        assertTrue("clock set > 5 min behind its high-water after a reboot", VisibilityRules.isExpired(s, rolledBack))
        assertNull(VisibilityRules.ageMs(s, rolledBack))
        // Within 5 min of the high-water: accepted, and the anchor counts from max(wall, wallHW).
        val nearly = FakeClock(wall = v + 2 * 3_600_000L - 60_000, elapsed = 5_000, boot = 8)
        assertFalse(VisibilityRules.isExpired(s, nearly))
        assertEquals(2 * 3_600_000L, VisibilityRules.anchorFor(s, nearly)!!.ageAtAnchorMs)
        // Same boot: the wall clock (and its high-water) plays no role.
        val sameBoot = FakeClock(wall = v - 86_400_000L, elapsed = 50_000L + 1_000, boot = 7)
        assertFalse(VisibilityRules.isExpired(s, sameBoot))
    }

    @Test
    fun noBootCountOrNoDateHeader_failsClosedUntilAFreshVisibility_NEW2() {
        val noBootNow = FakeClock(wall = v, elapsed = 50_000, boot = null)
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.EXTENDED), noBootNow))
        val c = clockAtVerification()
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.EXTENDED).copy(hubDateMs = null), c))
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.EXTENDED).copy(bootCount = null), c))
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.EXTENDED).copy(receivedElapsedMs = null), c))
        // A fresh answer with a Date header, received now, is fine.
        val fresh = VisibilityRules.fromHub(
            app.cloudbridge.android.core.network.HubVisibility(VisibilityInfo(policy = "strict", windowS = 900, verifiedAt = iso(v)), v),
            c,
        )
        assertFalse(VisibilityRules.isExpired(fresh, c))
    }

    @Test
    fun negativeAges_areExpired_exceptTheDateHeaderRoundingTolerance() {
        val c = clockAtVerification()
        // Hub Date one hour *before* verified_at: impossible, treat as expired.
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.EXTENDED).copy(hubDateMs = v - 3_600_000), c))
        // HTTP Date has 1 s resolution: 700 ms before verified_at is fine.
        assertFalse(VisibilityRules.isExpired(verified(VisibilityPolicy.STRICT).copy(hubDateMs = v - 700), c))
    }

    @Test
    fun windowIsTheMinimumOfHubAndPolicy_cappedAt7Days_andFailsClosed() {
        val c = clockAtVerification().apply { advance(901_000) }
        // Hub says 24 h but the policy is Strict: 15 min applies.
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.STRICT, windowS = 86_400), c))
        // Policy Extended but hub window 15 min: 15 min applies.
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.EXTENDED, windowS = 900), c))
        // Unknown policy, hub claims 30 days: capped to 7.
        val far = clockAtVerification().apply { advance(604_800_001) }
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.EXTENDED, windowS = 30L * 86_400).copy(policy = null), far))
        val fresh = clockAtVerification()
        assertTrue(VisibilityRules.isExpired(VisibilitySnapshot.Unknown, fresh))
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.STRICT).copy(policy = null, windowS = null), fresh))
        assertTrue(VisibilityRules.isExpired(verified(VisibilityPolicy.STRICT).copy(hubExpired = true), fresh))
        val garbage = VisibilityRules.fromHub(
            app.cloudbridge.android.core.network.HubVisibility(VisibilityInfo(policy = "strict", windowS = 900, verifiedAt = "yesterday"), v),
            fresh,
        )
        assertNull(garbage.verifiedAtMs)
        assertTrue(VisibilityRules.isExpired(garbage, fresh))
        assertNull(VisibilityRules.windowMs(VisibilitySnapshot(policy = null, windowS = null)))
    }

    // --- repository ---

    private fun TestScope.repo(
        store: VisibilityStore,
        clock: VisibilityClock,
        api: FakeVisibilityApi? = FakeVisibilityApi(),
        wipe: Boolean = true,
    ) = VisibilityRepository(store, { api?.api }, backgroundScope, clock, wipeComplete = wipe)

    @Test
    fun repeatedWipeFailure_isReported_L2() = runTest {
        val r = repo(InMemoryVisibilityStore(verified(VisibilityPolicy.STRICT)), clockAtVerification(), null, wipe = false)
        runCurrent()
        assertFalse(r.status.value.wipeFailed)
        r.markWipeFailed()
        runCurrent()
        assertTrue(r.status.value.wipeFailed)
        assertTrue(r.status.value.contentBlocked)
    }

    @Test
    fun nothingIsShownUntilTheStartupWipeCompletes_NEW3() = runTest {
        val r = repo(InMemoryVisibilityStore(verified(VisibilityPolicy.STRICT)), clockAtVerification(), null, wipe = false)
        runCurrent()
        r.onRevocationsSynced(0, r.revocationGeneration())
        runCurrent()
        assertEquals(VisibilityStatus.Loading, r.status.value)
        assertTrue(r.isBlockedNow())
        r.markWipeComplete()
        runCurrent()
        assertFalse(r.status.value.contentBlocked)
    }

    /** A hub that answers the same verification on every poll (the normal steady state). */
    private fun steadyHub(clock: FakeClock, verifiedAt: () -> Long = { v }, revokeSeq: () -> Long? = { 5 }, expired: () -> Boolean = { false }) =
        FakeVisibilityApi().apply {
            visibilityAnswer = { VisibilityInfo(policy = "strict", windowS = 900, verifiedAt = iso(verifiedAt()), revokeSeq = revokeSeq(), expired = expired()) }
            hubDate = { clock.wall }
        }

    @Test
    fun tenIdenticalPolls_neverStartANewGeneration_norBlock_NEW1() = runTest {
        val clock = clockAtVerification()
        val api = steadyHub(clock)
        val r = repo(InMemoryVisibilityStore(), clock, api)
        runCurrent()
        r.refresh()
        r.onRevocationsSynced(5, r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)
        val generation = r.revocationGeneration()
        val seen = mutableListOf<Boolean>()
        val watcher = backgroundScope.launch { r.status.collect { seen += it.contentBlocked } }
        repeat(10) {
            clock.advance(30_000) // the 30-s status poll
            r.refresh()
            runCurrent()
            assertFalse("poll $it", r.isBlockedNow())
        }
        assertEquals(generation, r.revocationGeneration())
        assertTrue("never blocked, not even for one emission", seen.none { it })
        watcher.cancel()
    }

    @Test
    fun aNewSweepWhoseRevokeSeqIsCovered_keepsRenderingWhileTheResyncRuns_NEW1() = runTest {
        val clock = clockAtVerification()
        var verifiedAt = v
        val r = repo(InMemoryVisibilityStore(), clock, steadyHub(clock, verifiedAt = { verifiedAt }))
        runCurrent()
        r.refresh()
        r.onRevocationsSynced(5, r.revocationGeneration())
        runCurrent()
        val before = r.revocationGeneration()

        clock.advance(600_000)
        verifiedAt = clock.wall // the connector finished a new sweep; revoke_seq still 5
        r.refresh()
        runCurrent()
        assertTrue("a new generation was started", r.revocationGeneration() > before)
        assertEquals("…but the previous one was CURRENT and nothing new to purge", RevocationState.CURRENT, r.status.value.revocations)
        assertFalse(r.status.value.contentBlocked)
    }

    @Test
    fun revokeSeqBelowTheCursor_isAHubRollback_notCarried_blockedUntilASyncSucceeds_M1() = runTest {
        val clock = clockAtVerification()
        var seq = 50L
        val r = repo(InMemoryVisibilityStore(), clock, steadyHub(clock, revokeSeq = { seq }))
        runCurrent()
        r.refresh()
        r.onRevocationsSynced(50, r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)
        val generation = r.revocationGeneration()

        seq = 3 // hub restored from an older backup
        r.refresh()
        runCurrent()
        assertTrue("a lower revoke_seq is a relevant change", r.revocationGeneration() > generation)
        assertTrue("not carried: blocked", r.status.value.contentBlocked)
        // A cursor above the hub's seq never counts as covered, even if some sync reported it.
        r.onRevocationsSynced(50, r.revocationGeneration())
        runCurrent()
        assertTrue(r.status.value.contentBlocked)
        // The reset sync brings the cursor to the hub's seq.
        r.onRevocationsSynced(3, r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)
    }

    @Test
    fun aFailedResync_isFailed_neverCarriedAsCurrent_M1() = runTest {
        val clock = clockAtVerification()
        var verifiedAt = v
        val r = repo(InMemoryVisibilityStore(), clock, steadyHub(clock, verifiedAt = { verifiedAt }))
        runCurrent()
        r.refresh()
        r.onRevocationsSynced(5, r.revocationGeneration())
        runCurrent()
        clock.advance(60_000)
        verifiedAt = clock.wall // new sweep, nothing new: carried, still rendering
        r.refresh()
        runCurrent()
        assertFalse(r.status.value.contentBlocked)
        r.onRevocationsFailed(r.revocationGeneration())
        runCurrent()
        assertEquals(RevocationState.FAILED, r.status.value.revocations)
        assertTrue(r.status.value.contentBlocked)
    }

    @Test
    fun warmResumeAfterMoreThan30s_requiresAFreshSync_M2() = runTest {
        val clock = clockAtVerification()
        val r = repo(InMemoryVisibilityStore(), clock, steadyHub(clock))
        runCurrent()
        r.refresh()
        r.onRevocationsSynced(5, r.revocationGeneration())
        runCurrent()

        r.onForeground(backgroundedForMs = 10_000) // short trip: keeps rendering
        runCurrent()
        assertFalse(r.status.value.contentBlocked)

        r.onForeground(backgroundedForMs = 31_000)
        runCurrent()
        assertEquals("Checking until the sync succeeds", RevocationState.PENDING, r.status.value.revocations)
        assertTrue(r.status.value.contentBlocked)
        r.onRevocationsFailed(r.revocationGeneration()) // offline warm resume
        runCurrent()
        assertEquals("same as an offline cold start", RevocationState.FAILED, r.status.value.revocations)
        r.onRevocationsSynced(5, r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)
    }

    @Test
    fun hubContact_setsTheWallHighWaterToTheHubClock_M3() = runTest {
        val clock = clockAtVerification()
        val store = InMemoryVisibilityStore()
        val api = steadyHub(clock).apply { hubDate = { v + 42_000 } }
        val r = repo(store, clock, api)
        runCurrent()
        r.refresh()
        assertEquals(v + 42_000, store.snapshot.wallHighWaterMs)
    }

    @Test
    fun revokeSeqPastTheCursor_hubExpiry_or423_blockUntilSynced_NEW1() = runTest {
        val clock = clockAtVerification()
        var seq = 5L
        var hubExpired = false
        val r = repo(InMemoryVisibilityStore(), clock, steadyHub(clock, revokeSeq = { seq }, expired = { hubExpired }))
        runCurrent()
        r.refresh()
        r.onRevocationsSynced(5, r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)

        seq = 6 // something was revoked since our cursor
        r.refresh()
        runCurrent()
        assertTrue(r.status.value.contentBlocked)
        assertEquals(RevocationState.PENDING, r.status.value.revocations)
        r.onRevocationsSynced(6, r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)

        hubExpired = true
        r.refresh()
        runCurrent()
        assertTrue(r.status.value.contentBlocked)

        hubExpired = false
        r.refresh()
        r.onRevocationsSynced(6, r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)
        r.markExpired()
        runCurrent()
        assertTrue(r.status.value.contentBlocked)
    }

    /** A clock whose real time is the test scheduler's virtual time. */
    private class SchedulerClock(private val scope: TestScope, private val base: Long) : VisibilityClock {
        override fun wallMs() = base + scope.testScheduler.currentTime
        override fun elapsedMs() = 50_000L + scope.testScheduler.currentTime
        override fun bootCount() = 7
    }

    @Test
    fun repository_blocksUntilLoadedAndPurged_thenTheTickerFlipsAtTheWindow() = runTest {
        val store = InMemoryVisibilityStore(verified(VisibilityPolicy.STRICT))
        val r = repo(store, SchedulerClock(this, v), api = null)
        assertTrue(r.status.value.contentBlocked)
        runCurrent()
        assertTrue(r.status.value.loaded)
        assertFalse(r.status.value.expired)
        assertEquals("cold start: revocations not yet synced", RevocationState.PENDING, r.status.value.revocations)
        assertTrue(r.status.value.contentBlocked)
        assertTrue(r.isBlockedNow())

        r.onRevocationsSynced(cursor = 0, startedInGeneration = r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)
        assertFalse(r.isBlockedNow())

        advanceTimeBy(900_000); runCurrent()
        assertFalse(r.status.value.expired)
        advanceTimeBy(2); runCurrent()
        assertTrue("expired by the ticker", r.status.value.expired)
        assertTrue(r.isBlockedNow())
    }

    @Test
    fun deepSleep_reevaluateOnWakeExpiresWithoutAnyDelayFiring() = runTest {
        val clock = clockAtVerification()
        val store = InMemoryVisibilityStore(verified(VisibilityPolicy.STRICT))
        val r = repo(store, clock, api = null)
        runCurrent()
        r.onRevocationsSynced(0, r.revocationGeneration())
        runCurrent()
        assertFalse(r.status.value.contentBlocked)

        clock.elapsed += 2 * 3_600_000 // two hours of deep sleep: coroutine time did not move
        assertTrue("the synchronous gate sees it immediately", r.isBlockedNow())
        r.reevaluate()                 // screen on / resume / time change
        runCurrent()
        assertTrue(r.status.value.expired)
    }

    @Test
    fun everyNewVerification_blocksUntilASyncStartedInThatGenerationSucceeds() = runTest {
        val clock = clockAtVerification()
        val api = FakeVisibilityApi().apply {
            visibilityAnswer = { VisibilityInfo(policy = "strict", windowS = 900, verifiedAt = iso(clock.wall), revokeSeq = 10) }
            hubDate = { clock.wall }
        }
        val r = repo(InMemoryVisibilityStore(), clock, api)
        runCurrent()
        val before = r.revocationGeneration()
        r.refresh()
        runCurrent()
        assertTrue(r.revocationGeneration() > before)
        assertTrue(r.status.value.contentBlocked)

        r.onRevocationsSynced(10, startedInGeneration = before) // a sync that started before this verification
        runCurrent()
        assertEquals(RevocationState.PENDING, r.status.value.revocations)

        r.onRevocationsSynced(9, r.revocationGeneration())      // cursor behind the hub's revoke_seq
        runCurrent()
        assertEquals(RevocationState.FAILED, r.status.value.revocations)
        assertTrue(r.status.value.contentBlocked)

        r.refresh()
        r.onRevocationsFailed(r.revocationGeneration())
        runCurrent()
        assertEquals(RevocationState.FAILED, r.status.value.revocations)

        r.onRevocationsSynced(10, r.revocationGeneration())
        runCurrent()
        assertEquals(RevocationState.CURRENT, r.status.value.revocations)
        assertFalse(r.status.value.contentBlocked)
    }

    @Test
    fun offline_usesTheCachedVerificationAcrossARestart() = runTest {
        // Verified 25 h ago (before a reboot) under Balanced; offline now.
        val store = InMemoryVisibilityStore(verified(VisibilityPolicy.BALANCED))
        val clock = FakeClock(wall = v + 25 * 3_600_000L, elapsed = 1_000, boot = 8)
        val api = FakeVisibilityApi().apply { visibilityError = IOException("offline") }
        val r = repo(store, clock, api)
        runCurrent()
        assertTrue(r.status.value.expired)
        assertEquals(v, r.status.value.lastVerifiedAtMs)
        try { r.refresh(); fail() } catch (_: IOException) {}
        assertTrue(r.status.value.expired)
    }

    @Test
    fun a423_persists_andAnOlderVisibilityAnswerCannotClearIt() = runTest {
        val clock = clockAtVerification()
        val store = InMemoryVisibilityStore(verified(VisibilityPolicy.EXTENDED))
        val api = FakeVisibilityApi().apply {
            visibilityAnswer = { VisibilityInfo(policy = "strict", windowS = 900, verifiedAt = iso(clock.wall), expired = false) }
            hubDate = { clock.wall }
        }
        val r = repo(store, clock, api)
        runCurrent()

        // L7: the /visibility request is in flight when a 423 arrives elsewhere; its (older) answer must not win.
        api.duringVisibility = { r.markExpired() }
        r.refresh()
        runCurrent()
        assertTrue(r.status.value.expired)
        assertTrue(store.snapshot.hubExpired)
        val restarted = repo(store, clock, null)
        runCurrent()
        assertTrue("423 survives a restart", restarted.status.value.expired)

        // /visibility itself answering 423.
        api.duringVisibility = {}
        api.visibilityError = VisibilityExpiredException()
        try { r.refresh(); fail() } catch (_: VisibilityExpiredException) {}
        assertTrue(r.status.value.expired)

        // A request started after the 423: a fresh verification clears it.
        api.visibilityError = null
        r.refresh()
        runCurrent()
        assertFalse(r.status.value.expired)
        assertFalse(store.snapshot.hubExpired)
    }

    @Test
    fun relaxing_showsReverifying_untilTheNextVerification() = runTest {
        val clock = clockAtVerification()
        var verifiedAt: String? = null
        val api = FakeVisibilityApi().apply {
            visibilityAnswer = { VisibilityInfo(policy = "balanced", windowS = 86_400, verifiedAt = verifiedAt) }
            hubDate = { clock.wall }
        }
        val r = repo(InMemoryVisibilityStore(), clock, api)
        runCurrent()
        r.setPolicy(VisibilityPolicy.BALANCED, false, nonce = "n", signature = "s") // hub cleared verified_at
        runCurrent()
        assertTrue(r.status.value.expired)
        assertTrue(r.status.value.reverifying)
        verifiedAt = iso(clock.wall)
        r.refresh()
        runCurrent()
        assertFalse(r.status.value.expired)
        assertFalse(r.status.value.reverifying)
    }

    @Test
    fun highWaterMark_isPersistedAsTimePasses() = runTest {
        val store = InMemoryVisibilityStore(verified(VisibilityPolicy.BALANCED))
        val r = repo(store, SchedulerClock(this, v), null)
        runCurrent()
        advanceTimeBy(120_000); runCurrent()
        r.reevaluate(); runCurrent()
        assertTrue(store.snapshot.ageHighWaterMs >= 60_000)
    }
}
