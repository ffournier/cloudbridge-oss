// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.network.model.VisibilityInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Regression: the hub (`kv visibility_policy`) is the source of truth for the policy; the app shows the
 * hub's policy after a restart or reboot from the persisted snapshot (display only), and can tell whether the hub
 * holds the phone's step-up key (`stepup_key_sha256`, hub 0.2.2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PolicyPersistenceAndKeyStatusTest {
    private val v = 1_795_600_000_000L
    private val digest = "0f".repeat(32)

    private fun TestScope.repo(store: VisibilityStore, clock: VisibilityClock, api: FakeVisibilityApi?, wipe: Boolean = true) =
        VisibilityRepository(store, { api?.api }, backgroundScope, clock, wipeComplete = wipe)

    @Test
    fun hubPolicy_isShownAfterARestart_offline_andBeforeTheStartupWipe_butNeverUnlocksContent() = runTest {
        val clock = FakeClock(wall = v, elapsed = 50_000, boot = 7)
        val store = InMemoryVisibilityStore()
        val api = FakeVisibilityApi().apply {
            visibilityAnswer = { VisibilityInfo(policy = "balanced", windowS = 86_400, verifiedAt = null) }
        }
        val first = repo(store, clock, api)
        runCurrent()
        first.setPolicy(VisibilityPolicy.BALANCED, false, "n", "s")
        runCurrent()
        assertEquals(VisibilityPolicy.BALANCED, first.lastKnownPolicy.value)

        // Reboot: new process, offline, startup wipe not finished yet.
        val rebooted = FakeClock(wall = v + 3_600_000, elapsed = 1_000, boot = 8)
        val offline = FakeVisibilityApi().apply { visibilityError = IOException("offline") }
        val second = repo(store, rebooted, offline, wipe = false)
        runCurrent()
        assertEquals("display: the hub's last policy", VisibilityPolicy.BALANCED, second.lastKnownPolicy.value)
        assertNull("status stays Loading until the wipe completes", second.status.value.policy)
        assertTrue("content stays blocked", second.isBlockedNow())
    }

    @Test
    fun hubPolicy_replacesTheCachedOne_onTheNextRefresh() = runTest {
        val clock = FakeClock(wall = v, elapsed = 50_000, boot = 7)
        val store = InMemoryVisibilityStore(VisibilitySnapshot(policy = VisibilityPolicy.EXTENDED, windowS = 604_800))
        var hubPolicy = "strict"
        val api = FakeVisibilityApi().apply { visibilityAnswer = { VisibilityInfo(policy = hubPolicy, windowS = 900) } }
        val r = repo(store, clock, api)
        runCurrent()
        assertEquals(VisibilityPolicy.EXTENDED, r.lastKnownPolicy.value)
        r.refresh()
        runCurrent()
        assertEquals(VisibilityPolicy.STRICT, r.lastKnownPolicy.value)
        assertEquals(VisibilityPolicy.STRICT, store.snapshot.policy)
        hubPolicy = "balanced"
        r.refresh()
        runCurrent()
        assertEquals(VisibilityPolicy.BALANCED, r.lastKnownPolicy.value)
    }

    @Test
    fun hubStepUpKey_isTakenFromGetVisibility_onlyAndResetOnUnpair() = runTest {
        val clock = FakeClock(wall = v, elapsed = 50_000, boot = 7)
        var answer = VisibilityInfo(policy = "strict", windowS = 900, stepUpKeySha256 = digest.uppercase())
        val api = FakeVisibilityApi().apply { visibilityAnswer = { answer } }
        val r = repo(InMemoryVisibilityStore(), clock, api)
        runCurrent()
        assertEquals(HubStepUpKey.Unknown, r.hubStepUpKey.value)
        r.refresh()
        assertEquals(HubStepUpKey.Reported(digest), r.hubStepUpKey.value)
        // The PUT answer carries no key information: it must not overwrite what GET said.
        answer = VisibilityInfo(policy = "strict", windowS = 900)
        r.setPolicy(VisibilityPolicy.STRICT, false, null, null)
        assertEquals(HubStepUpKey.Reported(digest), r.hubStepUpKey.value)
        // An older hub (field absent) on GET: unknown again.
        r.refresh()
        assertEquals(HubStepUpKey.Unknown, r.hubStepUpKey.value)
        answer = VisibilityInfo(policy = "strict", windowS = 900, stepUpKeySha256 = null)
        r.refresh()
        assertEquals(HubStepUpKey.Reported(null), r.hubStepUpKey.value)
        r.reset()
        assertEquals(HubStepUpKey.Unknown, r.hubStepUpKey.value)
    }

    @Test
    fun keyStatus_derivation() {
        val local = digest
        assertEquals(StepUpKeyStatus.REGISTERED, StepUpKeyStatus.derive(HubStepUpKey.Reported(digest), local))
        assertEquals(StepUpKeyStatus.REGISTERED, StepUpKeyStatus.derive(HubStepUpKey.Reported(digest), local.uppercase()))
        assertEquals(StepUpKeyStatus.MISSING_LOCAL, StepUpKeyStatus.derive(HubStepUpKey.Reported(digest), null))
        assertEquals(StepUpKeyStatus.MISMATCH, StepUpKeyStatus.derive(HubStepUpKey.Reported(digest), "aa".repeat(32)))
        assertEquals(StepUpKeyStatus.NOT_REGISTERED, StepUpKeyStatus.derive(HubStepUpKey.Reported(null), local))
        assertEquals(StepUpKeyStatus.NOT_REGISTERED, StepUpKeyStatus.derive(HubStepUpKey.Reported(null), null))
        assertEquals(StepUpKeyStatus.UNKNOWN, StepUpKeyStatus.derive(HubStepUpKey.Unknown, local))
        assertEquals(StepUpKeyStatus.UNKNOWN, StepUpKeyStatus.derive(HubStepUpKey.Unknown, null))
    }
}
