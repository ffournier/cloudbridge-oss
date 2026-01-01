// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.lifecycle.SavedStateHandle
import androidx.paging.PagingData
import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.db.MonthEntity
import app.cloudbridge.android.core.data.photos.AssetListKey
import app.cloudbridge.android.core.data.photos.PhotoLibrary
import app.cloudbridge.android.core.data.visibility.PurgeEvent
import app.cloudbridge.android.core.data.visibility.RevocationState
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy
import app.cloudbridge.android.core.data.visibility.VisibilityStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** §5b: unless Allowed, the Photos UI state exposes no image model, metadata or count (no pixels tested). */
@OptIn(ExperimentalCoroutinesApi::class)
class PhotosVisibilityTest {

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    /** Synthetic cached library: what Room would hold from before the expiry. */
    private class FakeLibrary(val present: Set<String> = setOf("A1")) : PhotoLibrary {
        var pagerCalls = 0
        var refreshes = 0
        override fun pager(key: AssetListKey): Flow<PagingData<AssetEntity>> {
            pagerCalls++
            return flowOf(PagingData.empty())
        }
        override val albums = MutableStateFlow(listOf(AlbumEntity("alb1", "Synthetic album", "album", null, 42, "A1", 0)))
        override val months = MutableStateFlow(listOf(MonthEntity(2026, 11, 312, "A1")))
        override suspend fun refreshAlbums() { refreshes++ }
        override suspend fun refreshMonths() { refreshes++ }
        override fun thumbUrl(id: String): String = "https://hub.test:8640/api/v1/assets/$id/thumb"
        override suspend fun exists(id: String) = id in present
    }

    private val live = VisibilityStatus(true, false, VisibilityPolicy.STRICT, 900, 1_000L, RevocationState.CURRENT)
    private val expired = live.copy(expired = true)

    private fun vm(
        library: FakeLibrary,
        status: MutableStateFlow<VisibilityStatus>,
        purges: Flow<PurgeEvent> = flowOf(),
        saved: SavedStateHandle = SavedStateHandle(),
        blockedNow: () -> Boolean = { status.value.contentBlocked },
        reevaluate: () -> Unit = {},
    ) = PhotosViewModel(saved, library, flowOf(4), {}, status, purges, blockedNow, reevaluate)

    @Test
    fun expired_exposesNoImageModelsMetadataOrCounts_andNeverOpensThePager() = runTest {
        val library = FakeLibrary()
        val status = MutableStateFlow(expired)
        val vm = vm(library, status, saved = SavedStateHandle(mapOf("selected" to "A1")))

        assertEquals(PhotosAccess.Expired(1_000L), vm.access.value)
        assertNull("no thumbnail model", vm.thumbUrl("A1"))
        assertTrue("no album titles, counts or covers", vm.albums.value.isEmpty())
        assertTrue("no month counts", vm.months.value.isEmpty())
        assertNull("viewer selection dropped", vm.selectedId.value)
        vm.gridItems.first()
        vm.assets.first()
        assertEquals("no pager over cached Room rows is created while expired", 0, library.pagerCalls)
        vm.refreshMetadata()
        assertEquals(0, library.refreshes)
    }

    @Test
    fun verifiedButNotPurged_isBlocked_pendingIsChecking_failedIsUnconfirmed_H1() = runTest {
        val library = FakeLibrary()
        val status = MutableStateFlow(live.copy(revocations = RevocationState.PENDING))
        val vm = vm(library, status)
        assertEquals(PhotosAccess.Checking, vm.access.value)
        assertNull(vm.thumbUrl("A1"))
        assertTrue(vm.albums.value.isEmpty())
        vm.gridItems.first()
        assertEquals(0, library.pagerCalls)

        status.value = live.copy(revocations = RevocationState.FAILED)
        runCurrent()
        assertEquals(PhotosAccess.Unconfirmed(1_000L), vm.access.value)
        assertNull(vm.thumbUrl("A1"))

        status.value = live
        runCurrent()
        assertEquals(PhotosAccess.Allowed, vm.access.value)
        assertNotNull(vm.thumbUrl("A1"))
        assertEquals(1, vm.albums.value.size)
        assertEquals(312L, vm.months.value[2026 to 11])
        vm.gridItems.first()
        assertTrue(library.pagerCalls > 0)
    }

    @Test
    fun tenConsecutivePolls_neverReblockOrCloseTheViewer_NEW1() = runTest {
        val library = FakeLibrary()
        val status = MutableStateFlow(live)
        val vm = vm(library, status)
        vm.select("A1")
        val accesses = mutableListOf<PhotosAccess>()
        val watcher = backgroundScope.launch { vm.access.collect { accesses += it } }
        repeat(10) { poll ->
            // Each 30-s poll re-applies the hub answer; a new sweep may even move verified_at forward.
            status.value = live.copy(lastVerifiedAtMs = 1_000L + poll * 30_000L)
            runCurrent()
            assertEquals("poll $poll", "A1", vm.selectedId.value)
            assertNotNull(vm.thumbUrl("A1"))
        }
        assertTrue(accesses.all { it == PhotosAccess.Allowed })
        watcher.cancel()
    }

    @Test
    fun repeatedWipeFailure_showsTheReinstallMessage_L2() = runTest {
        val vm = vm(FakeLibrary(), MutableStateFlow(VisibilityStatus.Loading.copy(wipeFailed = true)))
        assertEquals(PhotosAccess.WipeFailed, vm.access.value)
        assertNull(vm.thumbUrl("A1"))
        assertEquals("CloudBridge couldn't clear old data — reinstall or clear app storage.", WIPE_FAILED_TEXT)
    }

    @Test
    fun reverifyingAfterRelax_isExposed() = runTest {
        val vm = vm(FakeLibrary(), MutableStateFlow(expired.copy(reverifying = true)))
        assertEquals(PhotosAccess.Expired(1_000L, reverifying = true), vm.access.value)
    }

    @Test
    fun resume_reevaluates_andTheSynchronousGateWinsOverAStaleFlow_H2() = runTest {
        val status = MutableStateFlow(live)
        var clockSaysBlocked = false
        var reevaluations = 0
        val vm = vm(FakeLibrary(), status, blockedNow = { clockSaysBlocked }, reevaluate = { reevaluations++ })
        vm.select("A1")
        assertFalse(vm.onResume())
        assertNotNull(vm.thumbUrl("A1"))

        clockSaysBlocked = true // deep sleep passed the window; the flow has not ticked yet
        assertTrue(vm.onResume())
        assertEquals(2, reevaluations)
        assertNull("no image model even though the flow still says Allowed", vm.thumbUrl("A1"))
        assertNull(vm.selectedId.value)
    }

    @Test
    fun restoredSelectionNotInRoom_isCleared_L12() = runTest {
        val gone = vm(FakeLibrary(present = emptySet()), MutableStateFlow(live), saved = SavedStateHandle(mapOf("selected" to "Z9")))
        assertNull(gone.selectedId.value)
        val kept = vm(FakeLibrary(present = setOf("A1")), MutableStateFlow(live), saved = SavedStateHandle(mapOf("selected" to "A1")))
        assertEquals("A1", kept.selectedId.value)
    }

    @Test
    fun purgeOfTheOpenAsset_dropsTheViewerSelection() = runTest {
        val purges = MutableSharedFlow<PurgeEvent>(extraBufferCapacity = 4)
        val vm = vm(FakeLibrary(), MutableStateFlow(live), purges)
        vm.select("A1")
        purges.emit(PurgeEvent.Ids(setOf("Z9")))
        assertEquals("A1", vm.selectedId.value)
        purges.emit(PurgeEvent.Ids(setOf("A1")))
        assertNull(vm.selectedId.value)
        vm.select("B2")
        purges.emit(PurgeEvent.All)
        assertNull(vm.selectedId.value)
    }

    @Test
    fun playbackStopsWhenBlockedOrWhenThePlayingAssetIsPurged_evenOffTab_L11() = runTest {
        val status = MutableStateFlow(live)
        val purges = MutableSharedFlow<PurgeEvent>(extraBufferCapacity = 4)
        val saved = SavedStateHandle(mapOf("play_asset" to "V1", "play_position" to 1234L))
        // No UI is composed: the ViewModel alone must react.
        val playback = PlaybackViewModel(saved, { error("no player in a JVM test") }, { null }, status.map { it.contentBlocked }, purges)
        assertEquals("V1", playback.currentAssetId)
        purges.emit(PurgeEvent.Ids(setOf("other")))
        assertEquals("V1", playback.currentAssetId)
        purges.emit(PurgeEvent.Ids(setOf("V1")))
        assertNull(playback.currentAssetId)

        saved["play_asset"] = "V2"
        status.value = expired
        runCurrent()
        assertNull(playback.currentAssetId)
    }

    @Test
    fun messages_matchTheSpecifiedWording() {
        assertEquals("Visibility can't be verified — reconnect your Mac. Last verified: never.", visibilityExpiredText(null))
        assertEquals("Re-verifying with your Mac…", REVERIFYING_TEXT)
    }
}
