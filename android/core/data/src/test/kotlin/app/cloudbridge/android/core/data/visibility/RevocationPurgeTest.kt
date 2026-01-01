// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.network.model.RevokedPage
import app.cloudbridge.android.core.network.model.VisibilityInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class RevocationPurgeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun purge_removesRoomRowsCoversEveryCoilKey_andRemembersTheId() = runTest {
        val rows = FakeRows("A1", "B2", "C3").apply {
            albumCovers["alb"] = "B2"; monthCovers["2026-11"] = "B2"; monthCovers["2026-10"] = "A1"
        }
        val caches = FakeCaches().apply { seed("A1", "B2", "C3") }
        val purger = AssetPurger(rows, caches)

        purger.purge(listOf("B2"))

        assertEquals(setOf("A1", "C3"), rows.assets)
        assertNull(rows.albumCovers["alb"])
        assertNull(rows.monthCovers["2026-11"])
        assertEquals("A1", rows.monthCovers["2026-10"])
        for (key in HubImageKeys.all("B2")) {
            assertFalse("memory key $key", key in caches.memory)
            assertFalse("disk key $key", key in caches.disk)
        }
        assertFalse("preview file", "B2" in caches.files)
        assertTrue(HubImageKeys.thumb("A1") in caches.memory && HubImageKeys.thumb("C3") in caches.disk)
        assertTrue("session purged set (M2)", "B2" in purger.purgedIds)
        assertFalse("A1" in purger.purgedIds)
    }

    @Test
    fun revocationSync_pagesFromLastSeq_purgesEachId_andPersistsTheCursor() = runTest {
        val rows = FakeRows("A1", "B2", "C3", "D4")
        val caches = FakeCaches().apply { seed("A1", "B2", "C3", "D4") }
        val store = InMemoryVisibilityStore().apply { lastSeq = 40 }
        val fake = FakeVisibilityApi().apply {
            revokedPages += RevokedPage(listOf("A1", "B2"), nextSeq = 42) // full page (limit 2): ask again
            revokedPages += RevokedPage(listOf("C3"), nextSeq = 43)       // short page: done
        }
        val sync = RevocationSync({ fake.api }, store, AssetPurger(rows, caches), pageLimit = 2)

        assertEquals(RevocationResult(3, 43), sync.sync())
        // L7: a short page is not the end; paging stops only when next_seq no longer advances.
        assertEquals(listOf(40L to 2, 42L to 2, 43L to 2), fake.revokedCalls)
        assertEquals(43L, store.lastSeq)
        assertEquals(setOf("D4"), rows.assets)
        assertEquals(setOf(HubImageKeys.thumb("D4"), HubImageKeys.preview("D4")), caches.memory)

        assertEquals(RevocationResult(0, 43), sync.sync())
        assertEquals(43L to 2, fake.revokedCalls.last())
    }

    @Test
    fun shortPagesKeepPaging_whileNextSeqAdvances_L7() = runTest {
        val rows = FakeRows("A1", "B2", "C3")
        val store = InMemoryVisibilityStore().apply { lastSeq = 0 }
        val fake = FakeVisibilityApi().apply {
            revokedPages += RevokedPage(listOf("A1"), nextSeq = 5) // short page, but more exists
            revokedPages += RevokedPage(listOf("B2"), nextSeq = 9)
        }
        RevocationSync({ fake.api }, store, AssetPurger(rows, FakeCaches()), pageLimit = 1000).sync()
        assertEquals(setOf("C3"), rows.assets)
        assertEquals(9L, store.lastSeq)
        assertEquals(listOf(0L, 5L, 9L), fake.revokedCalls.map { it.first })
    }

    @Test
    fun aCursorAboveTheHubsFreshRevokeSeq_isARollback_andResets_M1() = runTest {
        val rows = FakeRows("A1")
        val caches = FakeCaches().apply { seed("A1") }
        val store = InMemoryVisibilityStore().apply { lastSeq = 50 }
        val fake = FakeVisibilityApi().apply { revokedPages += RevokedPage(emptyList(), nextSeq = 3) }
        // Even if the hub answers next_seq == since instead of signalling a reset, the fresh revoke_seq gives it away.
        val result = RevocationSync({ fake.api }, store, AssetPurger(rows, caches)).sync(hubRevokeSeq = 3)
        assertEquals(-1, result.purged)
        assertEquals(1, rows.wipedAll)
        assertEquals(1, caches.wipedAll)
        assertEquals(0L, fake.revokedCalls.first().first)
        assertEquals(3L, store.lastSeq)
    }

    @Test
    fun anyAsset404_includingThumb_triggersADebouncedRevokedSync_M4() = runTest {
        val rows = FakeRows("A1", "B2")
        val caches = FakeCaches().apply { seed("A1", "B2") }
        val purger = AssetPurger(rows, caches)
        val store = InMemoryVisibilityStore().apply { lastSeq = 0 }
        val fake = FakeVisibilityApi().apply { revokedPages += RevokedPage(listOf("A1"), nextSeq = 1) }
        val visibility = VisibilityRepository(store, { null }, backgroundScope, FakeClock(), wipeComplete = true)
        val coordinator = VisibilityCoordinator({ visibility }, { RevocationSync({ fake.api }, store, purger) }, { purger }, backgroundScope)
        coordinator.start()
        runCurrent()
        repeat(5) { coordinator.onAssetNotFound("A1", app.cloudbridge.android.core.network.AssetRoute.THUMB) }
        runCurrent()
        assertTrue("thumb 404 alone doesn't revoke", "A1" in rows.assets)
        advanceTimeBy(VisibilityCoordinator.RESYNC_DEBOUNCE_MS + 1)
        runCurrent()
        assertFalse("the feed lists A1: purged", "A1" in rows.assets)
        assertTrue("A1" in purger.purgedIds)
        assertEquals("five 404s, one debounced sync (plus its end-of-feed check)", 2, fake.revokedCalls.size)
    }

    @Test
    fun noCursorYet_startsFromZero_andFailureLeavesTheCursorUntouched() = runTest {
        val store = InMemoryVisibilityStore()
        val fake = FakeVisibilityApi().apply { revokedPages += RevokedPage(emptyList(), nextSeq = 0) }
        val sync = RevocationSync({ fake.api }, store, AssetPurger(FakeRows(), FakeCaches()))
        assertEquals(RevocationResult(0, 0), sync.sync())
        assertEquals(0L to 1000, fake.revokedCalls.single())
        assertEquals("a persisted, non-null cursor now exists", 0L, store.lastSeq)

        val failing = InMemoryVisibilityStore().apply { lastSeq = 9 }
        val down = FakeVisibilityApi().apply { revokedError = IOException("offline") }
        try { RevocationSync({ down.api }, failing, AssetPurger(FakeRows(), FakeCaches())).sync(); fail() } catch (_: IOException) {}
        assertEquals(9L, failing.lastSeq)

        sync.reset()
        assertNull("unpair forgets the cursor, so the next start wipes", store.lastSeq)
    }

    @Test
    fun reset_purgesEveryPhotoTableAndCache_thenFetchesOnceMoreFromTheNewSeq() = runTest {
        val rows = FakeRows("A1", "B2").apply { albumCovers["alb"] = "A1" }
        val caches = FakeCaches().apply { seed("A1", "B2") }
        val store = InMemoryVisibilityStore().apply { lastSeq = 500 }
        val fake = FakeVisibilityApi().apply {
            revokedPages += RevokedPage(emptyList(), nextSeq = 3, reset = true)
            revokedPages += RevokedPage(emptyList(), nextSeq = 3)
        }
        val purger = AssetPurger(rows, caches)
        val events = mutableListOf<PurgeEvent>()
        val collector = backgroundScope.launchCollect(purger, events)
        runCurrent()

        assertEquals(RevocationResult(-1, 3), RevocationSync({ fake.api }, store, purger).sync())
        assertTrue(rows.assets.isEmpty() && rows.albumCovers.isEmpty())
        assertTrue(caches.memory.isEmpty() && caches.disk.isEmpty() && caches.files.isEmpty())
        assertEquals(listOf(500L to 1000, 3L to 1000), fake.revokedCalls)
        runCurrent()
        assertEquals(listOf<PurgeEvent>(PurgeEvent.All), events)
        collector.cancel()
    }

    @Test
    fun nextSeqBelowSince_isTreatedAsReset_L6() = runTest {
        val rows = FakeRows("A1")
        val caches = FakeCaches().apply { seed("A1") }
        val store = InMemoryVisibilityStore().apply { lastSeq = 100 }
        val fake = FakeVisibilityApi().apply { revokedPages += RevokedPage(emptyList(), nextSeq = 4, reset = false) }
        assertEquals(-1, RevocationSync({ fake.api }, store, AssetPurger(rows, caches)).sync().purged)
        assertEquals(1, rows.wipedAll)
        assertEquals(1, caches.wipedAll)
        assertEquals(4L, store.lastSeq)
    }

    @Test
    fun repeatedResets_doNotLoop() = runTest {
        val fake = FakeVisibilityApi().apply {
            repeat(5) { revokedPages += RevokedPage(emptyList(), nextSeq = 0, reset = true) }
        }
        RevocationSync({ fake.api }, InMemoryVisibilityStore(), AssetPurger(FakeRows(), FakeCaches())).sync()
        assertEquals(2, fake.revokedCalls.size)
    }

    @Test
    fun coordinator_404PurgesThatId_423Expires_andBlockedClearsCoilMemory() = runTest {
        val rows = FakeRows("A1", "B2")
        val caches = FakeCaches().apply { seed("A1", "B2") }
        val purger = AssetPurger(rows, caches)
        val clock = FakeClock(wall = 1_000_000, elapsed = 1_000)
        val store = InMemoryVisibilityStore(
            VisibilitySnapshot(VisibilityPolicy.STRICT, 900, verifiedAtMs = 1_000_000, hubDateMs = 1_000_000, receivedElapsedMs = 1_000, bootCount = 7),
        ).apply { lastSeq = 0 }
        val fake = FakeVisibilityApi()
        val visibility = VisibilityRepository(store, { null }, backgroundScope, clock, wipeComplete = true)
        val revocations = RevocationSync({ fake.api }, store, purger)
        val coordinator = VisibilityCoordinator({ visibility }, { revocations }, { purger }, backgroundScope)
        coordinator.start()
        runCurrent()
        assertTrue(coordinator.syncRevocations())
        runCurrent()
        assertFalse(visibility.status.value.contentBlocked)
        val clearsBefore = caches.memoryClears

        // NEW-5: a thumb 404 only evicts that cached thumbnail; it is not a revocation.
        coordinator.onAssetNotFound("A1", app.cloudbridge.android.core.network.AssetRoute.THUMB)
        runCurrent()
        assertEquals(setOf("A1", "B2"), rows.assets)
        assertFalse(HubImageKeys.thumb("A1") in caches.disk)
        assertTrue("preview file kept", "A1" in caches.files)
        assertFalse("not marked purged", "A1" in purger.purgedIds)

        // A 404 on detail, preview or original is a purge.
        coordinator.onAssetNotFound("B2", app.cloudbridge.android.core.network.AssetRoute.PREVIEW)
        runCurrent()
        assertEquals(setOf("A1"), rows.assets)
        assertFalse(HubImageKeys.thumb("B2") in caches.disk)
        assertTrue("B2" in purger.purgedIds)

        coordinator.onVisibilityExpired()
        runCurrent()
        assertTrue(visibility.status.value.expired)
        assertEquals("entering blocked clears the Coil memory cache", clearsBefore + 1, caches.memoryClears)
    }

    @Test
    fun coordinatorSync_failedRevocationsKeepContentBlocked_H1() = runTest {
        val clock = FakeClock()
        val rows = FakeRows("A1", "B2")
        val purger = AssetPurger(rows, FakeCaches())
        val store = InMemoryVisibilityStore()
        val fake = FakeVisibilityApi().apply {
            visibilityAnswer = { VisibilityInfo(policy = "strict", windowS = 900, verifiedAt = iso(clock.wall), revokeSeq = 1) }
            hubDate = { clock.wall }
            revokedError = IOException("revoked endpoint down")
        }
        val visibility = VisibilityRepository(store, { fake.api }, backgroundScope, clock, wipeComplete = true)
        val coordinator = VisibilityCoordinator({ visibility }, { RevocationSync({ fake.api }, store, purger) }, { purger }, backgroundScope)
        runCurrent()

        coordinator.sync()
        runCurrent()
        assertFalse("verified and fresh", visibility.status.value.expired)
        assertEquals(RevocationState.FAILED, visibility.status.value.revocations)
        assertTrue("…but still blocked: the revoked feed failed", visibility.status.value.contentBlocked)

        fake.revokedError = null
        fake.revokedPages += RevokedPage(listOf("A1"), nextSeq = 1)
        coordinator.sync()
        runCurrent()
        assertFalse(visibility.status.value.contentBlocked)
        assertEquals(setOf("B2"), rows.assets)
        assertEquals(1L, store.lastSeq)
    }

    private fun seedCache(): File {
        val cache = tmp.newFolder("cache")
        for (dir in StartupWipe.CACHE_DIRS + "unrelated") File(cache, "$dir/x.bin").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }
        return cache
    }

    @Test
    fun startupWipe_clearsAllPhotoRowsAndCacheDirs_writesTheMarker_thenNeverAgain_NEW3() = runTest {
        val cache = seedCache()
        val rows = FakeRows("A1", "B2")
        val store = InMemoryVisibilityStore(wipe = false).apply { lastSeq = 77 } // a cursor from before the wipe

        assertTrue(StartupWipe.ensure(store, rows, cache))
        assertTrue(rows.assets.isEmpty())
        for (dir in StartupWipe.CACHE_DIRS) assertFalse("$dir deleted", File(cache, dir).exists())
        assertTrue("unrelated files are kept", File(cache, "unrelated/x.bin").exists())
        assertTrue("legacy Coil URL-keyed cache is included", "image_cache" in StartupWipe.CACHE_DIRS)
        assertTrue(store.wipe)
        assertNull("the pre-wipe cursor is dropped", store.lastSeq)

        val rows2 = FakeRows("C3")
        assertTrue(StartupWipe.ensure(store, rows2, cache))
        assertEquals("marker present: no second wipe", setOf("C3"), rows2.assets)
    }

    @Test
    fun startupWipe_failure_writesNoMarker_andIsRetried_NEW3() = runTest {
        val cache = seedCache()
        val store = InMemoryVisibilityStore(wipe = false)
        val stubborn = FakeRows("A1").apply { failWipe = true }
        assertFalse("rows left behind", StartupWipe.ensure(store, stubborn, cache))
        assertFalse(store.wipe)

        // A directory that can't be deleted (read-only parent of its contents).
        val locked = File(cache, "previews").apply { mkdirs() }
        File(locked, "p.jpg").writeBytes(byteArrayOf(1))
        locked.setWritable(false)
        try {
            assertFalse("directory still exists", StartupWipe.ensure(store, FakeRows(), cache))
            assertFalse(store.wipe)
        } finally {
            locked.setWritable(true)
        }
        assertTrue("retry succeeds once it is possible", StartupWipe.ensure(store, FakeRows(), cache))
        assertTrue(store.wipe)
    }

    @Test
    fun startupWipe_anyExceptionMeansNotComplete_L1() = runTest {
        val throwing = object : VisibilityStore by InMemoryVisibilityStore(wipe = false) {
            override suspend fun setWipeComplete() = throw java.io.IOException("disk full")
        }
        assertFalse(StartupWipe.ensure(throwing, FakeRows("A1"), seedCache()))
        val throwingRows = object : PhotoRowStore by FakeRows() {
            override suspend fun deleteAllPhotoRows() = throw SecurityException("no")
        }
        assertFalse(StartupWipe.ensure(InMemoryVisibilityStore(wipe = false), throwingRows, tmp.newFolder()))
    }

    @Test
    fun inAppWipe_writesTheMarkerOnlyWhenTablesAreEmptyAndDirsGone_L3() = runTest {
        val cache = seedCache()
        val store = InMemoryVisibilityStore(wipe = false)
        assertFalse("rows left", StartupWipe.verifyInAppWipe(store, FakeRows("A1"), cache))
        assertFalse(store.wipe)
        assertTrue(StartupWipe.verifyInAppWipe(store, FakeRows(), cache))
        assertTrue(store.wipe)
        for (dir in StartupWipe.CACHE_DIRS) assertFalse(File(cache, dir).exists())
    }

    @Test
    fun noRevocationCursorIsWrittenBeforeTheWipeMarker_NEW3() = runTest {
        val store = InMemoryVisibilityStore(wipe = false)
        val fake = FakeVisibilityApi().apply { revokedPages += RevokedPage(emptyList(), nextSeq = 3) }
        try {
            RevocationSync({ fake.api }, store, AssetPurger(FakeRows(), FakeCaches())).sync()
            fail("must refuse before the wipe")
        } catch (_: IllegalStateException) {
        }
        assertNull(store.lastSeq)
        assertTrue("the hub was not even asked", fake.revokedCalls.isEmpty())
    }

    private fun CoroutineScope.launchCollect(purger: AssetPurger, into: MutableList<PurgeEvent>) =
        launch { purger.events.collect { into += it } }
}
