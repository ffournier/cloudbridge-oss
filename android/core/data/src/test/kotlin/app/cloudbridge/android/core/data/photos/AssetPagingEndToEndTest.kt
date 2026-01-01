// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.db.JdbcRoom
import app.cloudbridge.android.core.data.visibility.RoomPhotoRowStore
import app.cloudbridge.android.core.network.AssetFilter
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * End-to-end paging over the REAL Room runtime (JdbcRoom), the REAL production Pager configuration
 * ([AssetPaging.pager]), [AssetRemoteMediator] and [PagingStall], against a synthetic hub with the hub's keyset
 * semantics ([FakeHub]). The grid is emulated by [GridHarness], which accesses items exactly like LazyPagingItems.
 */
class AssetPagingEndToEndTest {
    private val room = JdbcRoom.open()
    private val db = room.db
    private val store = RoomAssetPageStore(db)

    @After
    fun tearDown() = room.close()

    private fun pager(
        hub: FakeHub,
        key: AssetListKey = AssetListKey(AssetFilter.ALL),
        clock: () -> Long = System::currentTimeMillis,
        beforeSave: suspend () -> Unit = {},
        afterSave: suspend (Set<String>) -> Unit = {},
        isPurged: (String) -> Boolean = { false },
        config: androidx.paging.PagingConfig = AssetPaging.config(),
    ) = AssetPaging.pager(
        db, key, store,
        fetch = { request, limit -> hub.fetch(request, limit) },
        beforeSave = beforeSave, afterSave = afterSave, isPurged = isPurged, clock = clock, config = config,
    )

    private fun grid(p: AssetPager, watchdog: Boolean = true) =
        GridHarness(p.flow, invalidate = if (watchdog) p::invalidate else null, onVisible = p::setVisible) { it.id }

    private fun rank(hub: FakeHub) = hub.items.withIndex().associate { it.value.id to it.index }

    private fun assertStrictHubOrder(snap: List<AssetEntity>, rank: Map<String, Int>) {
        for (i in 1 until snap.size) {
            val a = rank.getValue(snap[i - 1].id)
            val b = rank.getValue(snap[i].id)
            if (a >= b) throw AssertionError("presented order differs from hub order at $i: ${snap[i - 1].id} then ${snap[i].id}")
        }
    }

    // --- 1. a large library, scrolled to the very end ---

    @Test
    fun scrollsThroughTheWholeLibrary_everyItemOnceInHubOrder_allPagesRequested_memoryBounded() = runBlocking {
        val hub = FakeHub(LIBRARY)
        val p = pager(hub)
        grid(p).use { grid ->
            grid.awaitIdle()
            val rank = rank(hub)
            val result = grid.scrollToEnd(onWindow = { snap -> assertStrictHubOrder(snap, rank) })

            assertTrue("end of pagination reached", result.reachedEnd)
            assertEquals(hub.items.map { it.id }, result.order.map { it.id })
            assertEquals("the 1789 scans are the last items", "1789-07-14T10:00:00Z", result.order.last().createdAt)
            // REFRESH 200, then APPEND pages of 500: 1 + ceil((112498 - 200) / 500) = 226 requests.
            assertEquals("one request per page", 226, hub.requests.size)
            assertEquals("pages requested once each", hub.requests.size, hub.requests.map { it.cursor }.toSet().size)
            assertTrue("presented list bounded by maxSize, was ${grid.maxPresented}", grid.maxPresented <= MAX_PRESENTED)
            assertTrue(store.remoteKey(AssetListKey(AssetFilter.ALL).value)!!.endReached)
        }
    }

    // --- 2. regression for on-device session A (0.3.2): APPEND never fired again ---

    /**
     * Reproduces the 0.3.2 stall: slow work after the page write (0.3.2 made a revocation-sync network call there)
     * lets the new PagingSource generation request APPEND while the mediator's request is still pending; Paging
     * merges and then clears it, and nothing requests APPEND again. Without the watchdog the grid freezes.
     */
    @Test
    fun slowWorkAfterTheWrite_withoutWatchdog_freezesTheGrid_asOn032() = runBlocking {
        val hub = FakeHub(20_000)
        grid(pager(hub, afterSave = { delay(400) }), watchdog = false).use { grid ->
            grid.awaitIdle()
            try {
                grid.scrollToEnd(timeoutPerWaitMs = 6_000, stopWhen = { false })
                fail("expected the grid to freeze at the end of the loaded items")
            } catch (_: TimeoutCancellationException) {
                // Frozen: nothing loading, local rows exhausted, the hub has more, and no further request.
                val ls = grid.loadStates()!!
                assertEquals(androidx.paging.LoadType.APPEND, PagingStall.stalled(ls))
                assertTrue("only a few pages were ever requested: ${hub.requests.size}", hub.requests.size < 10)
            }
        }
    }

    @Test
    fun slowWorkAfterTheWrite_withTheWatchdog_keepsLoadingToTheEnd() = runBlocking {
        val hub = FakeHub(12_000)
        grid(pager(hub, afterSave = { delay(400) })).use { grid ->
            grid.awaitIdle()
            val result = grid.scrollToEnd(timeoutPerWaitMs = 20_000)
            assertTrue(result.reachedEnd)
            assertEquals(hub.items.map { it.id }, result.order.map { it.id })
        }
    }

    @Test
    fun revocationSyncBeforeTheWrite_evenWhenSlow_neverLosesAppend_withoutWatchdog() = runBlocking {
        val hub = FakeHub(8_000)
        grid(pager(hub, beforeSave = { delay(400) }), watchdog = false).use { grid ->
            grid.awaitIdle()
            val result = grid.scrollToEnd(timeoutPerWaitMs = 20_000)
            assertTrue(result.reachedEnd)
            assertEquals(hub.items.map { it.id }, result.order.map { it.id })
        }
    }

    /**
     * Regression for on-device session B: with the 0.3.2 wiring (Room's plain PagingSource, no placeholders) Room
     * reads the new generation's refresh key as an absolute offset while Paging computed it relative to the loaded
     * window, so the visible items vanish from the list when a page arrives (the grid jumps back).
     */
    @OptIn(androidx.paging.ExperimentalPagingApi::class)
    @Test
    fun wiring032_losesTheVisiblePositionWhenPagesArrive() = runBlocking {
        val hub = FakeHub(20_000)
        val key = AssetListKey(AssetFilter.ALL)
        val pager032 = androidx.paging.Pager(
            config = androidx.paging.PagingConfig(
                pageSize = 200, prefetchDistance = 120, initialLoadSize = 400, enablePlaceholders = false, maxSize = 3_000,
            ),
            remoteMediator = AssetRemoteMediator(key, store, { request, limit -> hub.fetch(request, limit) }),
            pagingSourceFactory = { db.assetDao().pagingSource(key.value) },
        )
        GridHarness(pager032.flow) { it.id }.use { grid ->
            grid.awaitIdle()
            try {
                grid.scrollToEnd(timeoutPerWaitMs = 10_000)
                fail("expected the visible position to be lost")
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!, e.message!!.contains("vanished"))
            }
        }
    }

    // --- 3. maxSize: pages dropped while scrolling down are re-read from Room when scrolling back ---

    @Test
    fun scrollingBackAfterPagesWereDropped_reloadsFromRoom_inOrder_withoutHubRequests() = runBlocking {
        val hub = FakeHub(15_000)
        grid(pager(hub)).use { grid ->
            grid.awaitIdle()
            val down = grid.scrollToEnd(stopWhen = { it.size >= 2_900 && hub.requests.size >= 20 })
            val requestsBefore = hub.requests.size
            val snap = grid.snapshot()
            assertTrue("pages were dropped from the front", grid.snapshot().first().id != hub.items.first().id)
            val up = grid.scrollToTop(startKey = snap[snap.size / 2].id)
            val rank = rank(hub)
            assertEquals("back at the newest item", hub.items.first().id, up.first().id)
            assertStrictHubOrder(up, rank)
            assertEquals("contiguous, nothing skipped", rank.getValue(up.last().id) + 1, up.size)
            assertTrue(down.order.size >= 2_900)
            assertEquals("scrolling back needs no hub request", requestsBefore, hub.requests.size)
            assertTrue(grid.maxPresented <= MAX_PRESENTED)
        }
    }

    // --- 4. REFRESH while scrolled deep (e.g. pull-to-refresh, or a new Pager after 15 minutes) ---

    @Test
    fun refreshWhileDeep_restartsFromTheTop_andStillReachesTheEndExactlyOnce() = runBlocking {
        val hub = FakeHub(9_000)
        val now = AtomicLong(1_000_000)
        val p = pager(hub, clock = { now.get() })
        grid(p).use { grid ->
            grid.awaitIdle()
            grid.scrollToEnd(stopWhen = { s -> s.isNotEmpty() && rank(hub).getValue(s.last().id) > 5_000 })
            val deepSize = grid.presenter.size
            now.addAndGet(16 * 60_000L)
            val before = hub.requests.size
            grid.refresh()
            // REFRESH replaces the list with the fresh top page: the list shrinks and the grid, now below its end,
            // clamps to the last cells and keeps composing them (placeholders until they load).
            kotlinx.coroutines.withTimeout(20_000) {
                while (hub.requests.drop(before).none { it.cursor == null } || grid.presenter.size >= deepSize) delay(5)
            }
            val size = grid.presenter.size
            val viewport = maxOf(0, size - 60) until size
            kotlinx.coroutines.withTimeout(20_000) {
                while (grid.snapshot().isEmpty()) {
                    grid.composeAbsolute(viewport)
                    delay(5)
                }
            }
            grid.composeAbsolute(viewport)
            grid.awaitIdle()
            assertTrue("the mirror was replaced (list of $size < $deepSize)", size < deepSize)
            val rank = rank(hub)
            val first = grid.snapshot().first()
            val result = grid.scrollToEnd(startKey = first.id)
            assertTrue(result.reachedEnd)
            val start = rank.getValue(first.id)
            assertEquals(hub.items.drop(start).map { it.id }, result.order.map { it.id })
        }
        // A brand-new Pager more than 15 minutes later (process restart) refreshes and pages to the end as well.
        now.addAndGet(16 * 60_000L)
        val requests = hub.requests.size
        grid(pager(hub, clock = { now.get() })).use { grid ->
            grid.awaitIdle()
            assertEquals("initialize() launched a REFRESH", null, hub.requests[requests].cursor)
            val result = grid.scrollToEnd()
            assertEquals(hub.items.map { it.id }, result.order.map { it.id })
        }
    }

    // --- 5. revocation purge in the middle of a scroll ---

    @Test
    fun revocationPurgeMidScroll_removesTheIds_andTheRestIsStillListedExactlyOnce() = runBlocking {
        val hub = FakeHub(10_000)
        val purged: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val rows = RoomPhotoRowStore(db)
        grid(pager(hub, isPurged = { it in purged })).use { grid ->
            grid.awaitIdle()
            val first = grid.scrollToEnd(stopWhen = { s -> s.isNotEmpty() && rank(hub).getValue(s.last().id) > 3_000 })
            // Revoke 40 already-loaded items (behind the viewport) and 40 not yet fetched.
            val revoked = (hub.items.subList(500, 540) + hub.items.subList(6_000, 6_040)).map { it.id }.toSet()
            hub.tombstoned += revoked
            purged += revoked
            rows.deleteAssets(revoked) // what AssetPurger does on a revocation
            grid.awaitIdle()
            val snapAfterPurge = grid.snapshot()
            assertTrue("purged rows leave the presented list", snapAfterPurge.none { it.id in revoked })
            val rest = grid.scrollToEnd(startKey = first.order.last().id, onWindow = { s ->
                assertTrue(s.none { it.id in revoked })
            })
            assertTrue(rest.reachedEnd)
            val all = (first.order.map { it.id }.filterNot { it in revoked } + rest.order.map { it.id }).distinct()
            val missing = hub.visible().map { it.id }.filterNot { it in all.toSet() }
            assertTrue(
                "missing ${missing.size}: ranks ${missing.firstOrNull()?.let(rank(hub)::get)}..${missing.lastOrNull()?.let(rank(hub)::get)}; " +
                    "first ended at ${rank(hub)[first.order.last().id]}, rest started at ${rank(hub)[rest.order.first().id]}; " +
                    "DEBUG requests=${hub.requests.size} key=${store.remoteKey(AssetListKey(AssetFilter.ALL).value)} " +
                    "states=${grid.loadStates()} presented=${grid.presenter.size} loadedLast=${rank(hub)[grid.snapshot().last().id]}",
                missing.isEmpty(),
            )
            assertEquals(hub.visible().map { it.id }, all)
            assertEquals(0, db.assetDao().let { dao -> revoked.count { dao.exists(it) } })
        }
    }

    // --- 6. filter switch: lists page independently and resume from their own cursor ---

    @Test
    fun filterSwitch_listsAreIndependent_andTheFirstResumesFromItsCursor() = runBlocking {
        val all = FakeHub(6_000, seed = 1)
        val favorites = FakeHub(1_234, seed = 2, idPrefix = "f") // distinct ids: one id has one created_at
        val clock = { 5_000_000L }
        val allKey = AssetListKey(AssetFilter.ALL)
        val favKey = AssetListKey(AssetFilter.FAVORITES)
        val firstPart = grid(pager(all, allKey, clock)).use { grid ->
            grid.awaitIdle()
            grid.scrollToEnd(stopWhen = { s -> s.isNotEmpty() && rank(all).getValue(s.last().id) > 2_000 }).order
        }
        grid(pager(favorites, favKey, clock)).use { grid ->
            grid.awaitIdle()
            val result = grid.scrollToEnd()
            assertTrue(result.reachedEnd)
            assertEquals(favorites.items.map { it.id }, result.order.map { it.id })
        }
        val requestsBefore = all.requests.size
        grid(pager(all, allKey, clock)).use { grid ->
            grid.awaitIdle()
            assertEquals("fresh cache: no refresh on return", requestsBefore, all.requests.size)
            val result = grid.scrollToEnd()
            assertTrue(result.reachedEnd)
            assertEquals(all.items.map { it.id }, result.order.map { it.id })
            assertTrue("the first visit scrolled", firstPart.isNotEmpty())
        }
    }

    // --- 7. timeline jump: an anchored list grows both ways ---

    @Test
    fun anchoredList_startsAtTheAnchor_andScrollsContinuouslyToBothEnds() = runBlocking {
        val hub = FakeHub(12_000)
        val target = hub.items[7_000]
        val anchorMs = KeysetPageMapper.parseInstantMs(target.createdAt)
        val key = AssetListKey(AssetFilter.ALL, anchorMs = anchorMs)
        val expectedFirst = hub.items.indexOfFirst { it.createdAt < target.createdAt }
        val rank = rank(hub)
        grid(pager(hub, key)).use { grid ->
            grid.awaitIdle()
            assertEquals("start_at sent", key.startAt, hub.requests.first().startAt)
            val older = grid.scrollToEnd(startKey = hub.items[expectedFirst].id, onWindow = { assertStrictHubOrder(it, rank) })
            // A jump fetches only what is near the view: no runaway chain of newer pages.
            assertTrue("newer pages before scrolling up: ${hub.requests.count { it.after != null }}", hub.requests.count { it.after != null } <= 4)
            assertTrue(older.reachedEnd)
            assertEquals(hub.items.drop(expectedFirst).map { it.id }, older.order.map { it.id })
            val newer = grid.scrollToTop(startKey = grid.snapshot().first().id)
            assertEquals("reached the newest item", hub.items.first().id, newer.first().id)
            val union = (newer.map { it.id } + older.order.map { it.id }).distinct()
            assertEquals(hub.items.map { it.id }, union.sortedBy { rank.getValue(it) })
            assertEquals(hub.items.size, union.size)
            assertTrue("PREPEND used after=", hub.requests.any { it.after != null })
        }
        // Only one anchored list is kept: a second jump drops the first one's rows and cursors.
        val other = AssetListKey(AssetFilter.ALL, anchorMs = anchorMs - 86_400_000L)
        grid(pager(hub, other)).use { it.awaitIdle() }
        assertEquals(null, store.remoteKey(key.value))
        assertEquals(null, store.remoteKey(key.prevValue))
        assertNotNull(store.remoteKey(other.value))
    }

    @Test
    fun anchoredList_atTheVeryTop_hasNoNewerPages() = runBlocking {
        val hub = FakeHub(1_000)
        val key = AssetListKey(AssetFilter.ALL, anchorMs = KeysetPageMapper.parseInstantMs("2030-01-01T00:00:00Z"))
        grid(pager(hub, key)).use { grid ->
            grid.awaitIdle()
            assertEquals(hub.items.first().id, grid.snapshot().first().id)
            assertFalse(hub.requests.any { it.after != null })
            assertEquals(true, store.remoteKey(key.prevValue)?.endReached)
        }
    }

    companion object {
        const val LIBRARY = 112_498
        /** maxSize plus one page of slack while a page is being dropped. */
        const val MAX_PRESENTED = 3_000 + 200
    }
}
