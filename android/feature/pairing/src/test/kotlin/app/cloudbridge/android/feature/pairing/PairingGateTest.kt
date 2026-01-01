// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.pairing

import app.cloudbridge.android.core.network.PairingInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingGateTest {
    private val fp = "0123456789abcdef".repeat(4)

    @Test
    fun privateHostNeedsMatchingSuffixOnly() {
        val info = PairingInfo("10.0.0.10", 8640, "ABCD1234EF", fp)
        assertTrue(PairingGate.canPair(info, "89abcdef", allowPublicHost = false))
        assertFalse(PairingGate.canPair(info, "", allowPublicHost = false))
        assertFalse(PairingGate.canPair(info, "89abcdee", allowPublicHost = false))
        assertFalse(PairingGate.canPair(info, "0123456789abcdef", allowPublicHost = false))
    }

    @Test
    fun publicHostAlsoNeedsAdvancedOverride() {
        val info = PairingInfo("hub.example.com", 8640, "ABCD1234EF", fp)
        assertFalse(PairingGate.canPair(info, "89abcdef", allowPublicHost = false))
        assertTrue(PairingGate.canPair(info, "89ABCDEF", allowPublicHost = true))
        assertFalse(PairingGate.canPair(info, "wrong", allowPublicHost = true))
    }
}
