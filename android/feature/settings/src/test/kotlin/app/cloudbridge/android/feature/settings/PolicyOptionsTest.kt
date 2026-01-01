// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import app.cloudbridge.android.core.data.visibility.HubStepUpKey
import app.cloudbridge.android.core.data.visibility.StepUpKeyStatus
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy.BALANCED
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy.EXTENDED
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy.STRICT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression: "Balanced" was not selectable although the hub held a key. Strict is always selectable
 * when paired; relaxing options are enabled only when their prerequisites hold, and say why when they don't.
 */
class PolicyOptionsTest {
    private val digest = "3c".repeat(32)
    private val ready = StepUpEnvironment(localKeySha256 = digest, canAuthenticate = true)

    private fun unavailable(target: app.cloudbridge.android.core.data.visibility.VisibilityPolicy, current: app.cloudbridge.android.core.data.visibility.VisibilityPolicy? = STRICT, paired: Boolean = true, status: StepUpKeyStatus = StepUpKeyStatus.REGISTERED, env: StepUpEnvironment = ready) =
        PolicyOptions.availability(target, current, paired, status, env)

    @Test
    fun strict_isAlwaysSelectableWhenPaired_whateverTheKey() {
        for (status in StepUpKeyStatus.entries) {
            for (env in listOf(ready, StepUpEnvironment(), StepUpEnvironment(null, true))) {
                assertNull("$status $env", unavailable(STRICT, current = EXTENDED, status = status, env = env))
            }
        }
        assertEquals(PolicyUnavailable.NOT_PAIRED, unavailable(STRICT, paired = false))
    }

    @Test
    fun relaxing_withARegisteredKeyAndAScreenLock_isSelectable() {
        assertNull(unavailable(BALANCED))
        assertNull(unavailable(EXTENDED))
        // Hub offline / older than 0.2.2, but the phone has a key: the hub still verifies the signature.
        assertNull(unavailable(BALANCED, status = StepUpKeyStatus.UNKNOWN))
    }

    @Test
    fun relaxing_unavailable_saysWhy() {
        assertEquals(PolicyUnavailable.NOT_PAIRED, unavailable(BALANCED, paired = false))
        assertEquals(PolicyUnavailable.NO_SCREEN_LOCK, unavailable(BALANCED, env = ready.copy(canAuthenticate = false)))
        assertEquals(PolicyUnavailable.KEY_NOT_REGISTERED, unavailable(BALANCED, status = StepUpKeyStatus.NOT_REGISTERED))
        assertEquals(PolicyUnavailable.KEY_NOT_REGISTERED, unavailable(EXTENDED, status = StepUpKeyStatus.UNKNOWN, env = ready.copy(localKeySha256 = null)))
        assertEquals(PolicyUnavailable.KEY_MISSING_LOCAL, unavailable(BALANCED, status = StepUpKeyStatus.MISSING_LOCAL, env = ready.copy(localKeySha256 = null)))
        assertEquals(PolicyUnavailable.KEY_MISMATCH, unavailable(BALANCED, status = StepUpKeyStatus.MISMATCH))
        assertTrue(PolicyUnavailable.KEY_NOT_REGISTERED.offersRepair)
        assertTrue(PolicyUnavailable.KEY_NOT_REGISTERED.message.startsWith("Unavailable: this phone's confirmation key isn't registered with the hub."))
        assertEquals("Unavailable: set up a fingerprint or screen lock in Android Settings.", PolicyUnavailable.NO_SCREEN_LOCK.message)
        assertEquals("Unavailable: phone not paired.", PolicyUnavailable.NOT_PAIRED.message)
    }

    @Test
    fun tighteningFromExtendedToBalanced_needsNoKey() {
        assertNull(unavailable(BALANCED, current = EXTENDED, status = StepUpKeyStatus.NOT_REGISTERED, env = StepUpEnvironment()))
        // Unknown current policy: anything but Strict counts as relaxing.
        assertEquals(PolicyUnavailable.KEY_NOT_REGISTERED, unavailable(BALANCED, current = null, status = StepUpKeyStatus.NOT_REGISTERED))
    }

    @Test
    fun ownerScenario_hubHasTheKeyThePhoneHolds_balancedIsSelectable() {
        val ui = PolicyUi.build(STRICT, paired = true, hubKey = HubStepUpKey.Reported(digest), env = ready)
        assertEquals(StepUpKeyStatus.REGISTERED, ui.keyStatus)
        assertEquals("Confirmation key: Registered ✓", ui.keyLine)
        assertTrue(ui.options.all { it.enabled })
        // The 0.2.0 race: the hub kept an orphan key, the phone lost its own.
        val raced = PolicyUi.build(STRICT, paired = true, hubKey = HubStepUpKey.Reported(digest), env = ready.copy(localKeySha256 = null))
        assertEquals(StepUpKeyStatus.MISSING_LOCAL, raced.keyStatus)
        assertEquals(listOf(true, false, false), raced.options.map { it.enabled })
        assertTrue(raced.options.drop(1).all { it.unavailable?.offersRepair == true })
    }
}
