// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource
import androidx.paging.PagingState
import app.cloudbridge.android.core.data.db.AssetEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class TimelineTest {
    private val months = listOf(
        TimelineMonth(2026, 11, 100), TimelineMonth(2026, 10, 300), TimelineMonth(2025, 1, 100),
        TimelineMonth(1789, 7, 3), TimelineMonth(2024, 6, 0),
    )
    private val t = Timeline(months)

    @Test
    fun ordersNewestFirst_dropsEmptyMonths_andTotals() {
        assertEquals(listOf(2026 to 11, 2026 to 10, 2025 to 1, 1789 to 7), t.months.map { it.year to it.month })
        assertEquals(503L, t.total)
        assertEquals(listOf(2026 to 400L, 2025 to 100L, 1789 to 3L), t.years())
    }

    @Test
    fun fractionsMapToMonthsByCumulativeCount() {
        assertEquals(TimelineMonth(2026, 11, 100), t.monthAt(0f))
        assertEquals(TimelineMonth(2026, 10, 300), t.monthAt(0.2f))   // item 100 is the first of October
        assertEquals(TimelineMonth(2025, 1, 100), t.monthAt(0.8f))
        assertEquals(TimelineMonth(1789, 7, 3), t.monthAt(1f))
        assertEquals(0f, t.fractionOf(2026, 11))
        assertEquals(100f / 503, t.fractionOf(2026, 10))
        // A month the summary doesn't have maps to the next older one.
        assertEquals(t.fractionOf(2025, 1), t.fractionOf(2025, 6))
        assertEquals(1f, t.fractionOf(1700, 1))
        assertNull(Timeline(emptyList()).monthAt(0.5f))
    }

    @Test
    fun yearMarksAreThinnedToTheRequestedCount() {
        val many = Timeline((1990..2026).map { TimelineMonth(it, 6, 10) })
        assertTrue(many.yearMarks(12).size <= 12)
        assertEquals(2026, many.yearMarks(12).first().first)
    }

    @Test
    fun anchorIsTheFirstInstantOfTheFollowingMonthInTheDeviceZone() {
        val rome = ZoneId.of("Europe/Rome")
        assertEquals(Instant.parse("2019-03-31T22:00:00Z").toEpochMilli(), Timeline.anchorFor(2019, 3, rome))
        assertEquals(Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(), Timeline.anchorFor(2026, 12, ZoneOffset.UTC))
    }

    // --- month headers across page boundaries ---

    private fun asset(i: Int, at: String) = AssetEntity(
        id = "a%05d".format(i), createdAt = at, createdAtMs = Instant.parse(at).toEpochMilli(), mediaType = "image",
        subtypes = "", width = 1, height = 1, durationS = null, favorite = false, hasThumb = true, originalCached = false,
    )

    /** Offset source like Room's (itemsBefore/itemsAfter), pages of 5 so months straddle page boundaries. */
    private class ListSource(private val all: List<AssetEntity>) : PagingSource<Int, AssetEntity>() {
        override val jumpingSupported get() = true
        override fun getRefreshKey(state: PagingState<Int, AssetEntity>) = state.anchorPosition
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, AssetEntity> {
            val start = (params.key ?: 0).coerceIn(0, all.size)
            val (from, to) = when (params) {
                is LoadParams.Prepend -> maxOf(0, start - params.loadSize) to start
                else -> start to minOf(all.size, start + params.loadSize)
            }
            return LoadResult.Page(
                all.subList(from, to), prevKey = from.takeIf { it > 0 }, nextKey = to.takeIf { it < all.size },
                itemsBefore = from, itemsAfter = all.size - to,
            )
        }
    }

    @Test
    fun headersAppearOncePerMonth_evenWhenAMonthSpansPages_withAndWithoutPlaceholders() = runBlocking {
        // 7 in Nov 2026, 12 in Oct (spans 3 pages of 5), 1 in Sep, 3 in July 1789.
        val all = (0 until 7).map { asset(it, "2026-11-%02dT10:00:00Z".format(28 - it)) } +
            (7 until 19).map { asset(it, "2026-10-%02dT10:00:00Z".format(30 - (it - 7))) } +
            listOf(asset(19, "2026-09-15T10:00:00Z")) +
            (20 until 23).map { asset(it, "1789-07-%02dT10:00:00Z".format(20 - (it - 20))) }
        for (placeholders in listOf(false, true)) {
            val pager = Pager(PagingConfig(pageSize = 5, prefetchDistance = 1, initialLoadSize = 5, enablePlaceholders = placeholders)) {
                ListSource(all)
            }
            val presenter = object : PagingDataPresenter<GridItem>(Dispatchers.Unconfined) {
                override suspend fun presentPagingDataEvent(event: PagingDataEvent<GridItem>) = Unit
            }
            val job = launch(Dispatchers.Default) { presenter.collectFrom(pager.flow.first().withMonthHeaders(ZoneOffset.UTC)) }
            withTimeout(10_000) {
                // Walk the list like a scrolling grid until every photo is loaded.
                while (presenter.snapshot().items.count { it is GridItem.Photo } < all.size) {
                    for (i in 0 until presenter.size) presenter[i]
                    delay(5)
                }
            }
            val items = presenter.snapshot().items
            job.cancel()
            assertEquals(
                "placeholders=$placeholders",
                listOf("h-2026-11", "h-2026-10", "h-2026-9", "h-1789-7"),
                items.filterIsInstance<GridItem.Header>().map { it.key },
            )
            assertEquals(all.map { it.id }, items.filterIsInstance<GridItem.Photo>().map { it.asset.id })
            // Every header directly precedes the first photo of its month.
            items.forEachIndexed { i, item ->
                if (item is GridItem.Header) {
                    val next = items[i + 1] as GridItem.Photo
                    assertEquals(item.year to item.month, next.asset.yearMonth(ZoneOffset.UTC))
                }
            }
        }
    }
}
