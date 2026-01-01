// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review L4: a session's player is always released, including one attached after the session closed. */
class PlayerSlotTest {
    private val released = mutableListOf<String>()
    private val slot = PlayerSlot<String> { released += it }

    @Test
    fun attachAfterCloseReleasesImmediately() {
        slot.close()
        assertTrue(slot.isClosed)
        assertFalse(slot.attach("late-player"))
        assertEquals(listOf("late-player"), released)
    }

    @Test
    fun closeReleasesTheCurrentPlayer() {
        assertTrue(slot.attach("p1"))
        slot.close()
        assertEquals(listOf("p1"), released)
    }

    @Test
    fun replacingOrDetachingReleasesThePrevious() {
        slot.attach("p1")
        slot.attach("p2")
        assertEquals(listOf("p1"), released)
        slot.detach("p2")
        assertEquals(listOf("p1", "p2"), released)
        slot.close()
        assertEquals("nothing left to release", 2, released.size)
    }
}
