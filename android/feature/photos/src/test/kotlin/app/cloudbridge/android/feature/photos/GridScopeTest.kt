// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.network.AssetFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression: a filtered view must never look like the whole library, and the total must be the library's. */
class GridScopeTest {
    private val months = mapOf((2026 to 11) to 183L, (2026 to 10) to 1_000L, (2019 to 1) to 111_315L)
    private val trip = AlbumEntity("ALB1", "Trip", "album", null, 42, null, 0)

    @Test fun allShowsTheLibraryTotalFromTheHubMonthCounts() {
        val s = GridScope.of(AssetFilter.ALL, null, emptyList(), months)
        assertEquals(112_498L, s.count)
        assertFalse(s.filtered)
        assertEquals("Entire library", s.subtitle)
    }

    @Test fun noCountWhileMonthsAreEmptyEgVisibilityBlocked() {
        assertNull(GridScope.of(AssetFilter.ALL, null, emptyList(), emptyMap()).count)
    }

    @Test fun everyOtherFilterIsMarkedFilteredAndShowsNoLocalCount() {
        AssetFilter.entries.filter { it != AssetFilter.ALL }.forEach { f ->
            val s = GridScope.of(f, null, emptyList(), months)
            assertTrue(f.name, s.filtered)
            assertNull(f.name, s.count)
            assertTrue(f.name, s.subtitle.startsWith("Filtered"))
        }
        assertEquals("Filtered: last 30 days only", GridScope.of(AssetFilter.RECENT, null, emptyList(), months).subtitle)
    }

    @Test fun albumShowsItsHubCountAndIsFiltered() {
        val s = GridScope.of(AssetFilter.ALL, "ALB1", listOf(trip), months)
        assertEquals("Trip", s.title)
        assertEquals(42L, s.count)
        assertTrue(s.filtered)
        val v = GridScope.of(AssetFilter.VIDEOS, "ALB1", listOf(trip), months)
        assertNull(v.count)
        assertTrue(v.filtered)
    }

    /** A timeline jump is a position in the library, never "Entire library" and never the library total. */
    @Test fun jumpedWholeLibraryViewSaysWhereItStarts() {
        val s = GridScope.of(AssetFilter.ALL, null, emptyList(), months, anchor = 2019 to 1)
        assertEquals("From ${Timeline.label(2019, 1)}", s.subtitle)
        assertTrue(s.filtered)
        assertNull(s.count)
        assertNotEquals("Entire library", s.subtitle)
        // Albums and filters are not anchored: their own scope wins.
        assertEquals("Trip", GridScope.of(AssetFilter.ALL, "ALB1", listOf(trip), months, anchor = 2019 to 1).title)
        assertTrue(GridScope.of(AssetFilter.VIDEOS, null, emptyList(), months, anchor = 2019 to 1).subtitle.startsWith("Filtered"))
        assertEquals("Entire library", GridScope.of(AssetFilter.ALL, null, emptyList(), months, anchor = null).subtitle)
    }

    /** Review F1: album selected but not (yet) in the album list: never "Entire library", never the library total. */
    @Test fun selectedAlbumMissingFromTheListIsStillAnAlbumView() {
        for (albums in listOf(emptyList(), listOf(trip))) {
            AssetFilter.entries.forEach { f ->
                val s = GridScope.of(f, "GONE", albums, months)
                assertTrue(f.name, s.filtered)
                assertNull(f.name, s.count)
                assertNotEquals(f.name, "Entire library", s.subtitle)
            }
        }
    }
}
