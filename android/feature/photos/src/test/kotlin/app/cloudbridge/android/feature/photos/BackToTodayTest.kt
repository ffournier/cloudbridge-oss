// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackToTodayTest {
    @Test
    fun hiddenNearTheTop() {
        assertFalse(BackToToday.visible(firstVisibleIndex = 0, columns = 4, jumped = false))
        assertFalse(BackToToday.visible(firstVisibleIndex = 40, columns = 4, jumped = false))
    }

    @Test
    fun shownAfterALongScroll() {
        assertTrue(BackToToday.visible(firstVisibleIndex = 41, columns = 4, jumped = false))
        assertTrue(BackToToday.visible(firstVisibleIndex = 50_000, columns = 7, jumped = false))
    }

    @Test
    fun thresholdScalesWithColumns() {
        assertFalse(BackToToday.visible(firstVisibleIndex = 60, columns = 6, jumped = false))
        assertTrue(BackToToday.visible(firstVisibleIndex = 61, columns = 6, jumped = false))
    }

    @Test
    fun alwaysShownAfterAMonthJump() {
        assertTrue(BackToToday.visible(firstVisibleIndex = 0, columns = 4, jumped = true))
    }

    @Test
    fun zeroColumnsNeverDividesTheThresholdAway() {
        assertFalse(BackToToday.visible(firstVisibleIndex = 5, columns = 0, jumped = false))
        assertTrue(BackToToday.visible(firstVisibleIndex = 11, columns = 0, jumped = false))
    }

    @Test
    fun farScrollRestartsTheListInsteadOfScrollingThroughPlaceholders() {
        assertTrue(BackToToday.restartsList(firstVisibleIndex = 30_000, columns = 4, jumped = false))
        assertTrue(BackToToday.restartsList(firstVisibleIndex = 25, columns = 4, jumped = false))
    }

    @Test
    fun nearTheTopAnimates() {
        assertFalse(BackToToday.restartsList(firstVisibleIndex = 24, columns = 4, jumped = false))
        assertFalse(BackToToday.restartsList(firstVisibleIndex = 3, columns = 4, jumped = false))
    }

    @Test
    fun aMonthJumpAlwaysRestarts() {
        assertTrue(BackToToday.restartsList(firstVisibleIndex = 0, columns = 4, jumped = true))
    }
}
