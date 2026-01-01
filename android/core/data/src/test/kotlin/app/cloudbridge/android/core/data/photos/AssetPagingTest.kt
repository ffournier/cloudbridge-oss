// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadType
import androidx.paging.PagingConfig
import androidx.paging.PagingState
import androidx.paging.RemoteMediator
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.db.ListRemoteKeyEntity
import app.cloudbridge.android.core.network.AssetFilter
import app.cloudbridge.android.core.network.model.AssetPage
import app.cloudbridge.android.core.network.model.AssetSummary
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalPagingApi::class)
class AssetPagingTest {

    private fun summary(id: String, createdAt: String, vararg subtypes: String) = AssetSummary(
        id = id, createdAt = createdAt, mediaType = "image", subtypes = subtypes.toList(),
        width = 4032, height = 3024, favorite = false, hasThumb = true,
    )

    private class FakeStore : AssetPageStore {
        val keys = HashMap<String, ListRemoteKeyEntity>()
        val members = LinkedHashMap<String, MutableList<String>>()
        val saved = mutableListOf<Pair<MappedPage, Boolean>>()

        override suspend fun remoteKey(listKey: String) = keys[listKey]
        override suspend fun savePage(page: MappedPage, replace: Boolean) {
            saved += page to replace
            val list = members.getOrPut(page.listKey) { mutableListOf() }
            if (replace) list.clear()
            list += page.members.map { it.assetId }
            page.remoteKey?.let { keys[page.listKey] = it }
            page.prevKey?.let { keys[it.listKey] = it }
        }
    }

    private val emptyState = PagingState<Int, AssetEntity>(
        pages = emptyList(), anchorPosition = null, config = PagingConfig(pageSize = 200), leadingPlaceholderCount = 0,
    )

    @Test
    fun mapper_translatesSummaryAndCursor() {
        val page = AssetPage(
            items = listOf(summary("B", "2026-11-25T19:00:00Z", "live", "hdr"), summary("A", "2026-11-24T08:30:00Z")),
            nextCursor = "c2",
        )
        val mapped = KeysetPageMapper.map(AssetListKey(AssetFilter.LIVE), page, nowMs = 42)
        assertEquals("filter:live", mapped.listKey)
        assertEquals(listOf("B", "A"), mapped.assets.map { it.id })
        assertEquals(1_795_633_200_000L, mapped.assets[0].createdAtMs)
        assertEquals("live,hdr", mapped.assets[0].subtypes)
        assertEquals(listOf("live", "hdr"), mapped.assets[0].subtypeList)
        assertEquals(listOf("B", "A"), mapped.members.map { it.assetId })
        assertEquals(ListRemoteKeyEntity("filter:live", "c2", endReached = false, refreshedAtMs = 42), mapped.remoteKey)
    }

    @Test
    fun mapper_dropsItemsWithUnsafeIds() {
        val page = AssetPage(listOf(summary("ok_1", "2026-11-25T00:00:00Z"), summary("../x", "2026-11-25T00:00:00Z")), null)
        assertEquals(listOf("ok_1"), KeysetPageMapper.map(AssetListKey(AssetFilter.ALL), page, 0).assets.map { it.id })
    }

    @Test
    fun mapper_marksEndWhenCursorNull_andScopesAlbums() {
        val mapped = KeysetPageMapper.map(AssetListKey(AssetFilter.ALL, "alb1"), AssetPage(emptyList(), null), 1)
        assertEquals("album:alb1:all", mapped.listKey)
        assertTrue(mapped.remoteKey!!.endReached)
        assertNull(mapped.remoteKey!!.nextCursor)
        assertNull("not anchored: no newer-direction cursor", mapped.prevKey)
    }

    @Test
    fun mapper_anchoredPages_keepTheNewerCursorInItsOwnRow_andPrependLeavesTheOlderCursor() {
        val key = AssetListKey(AssetFilter.ALL, anchorMs = 1_700_000_000_000)
        assertEquals("filter:all@1700000000000", key.value)
        assertEquals("2023-11-14T22:13:20Z", key.startAt)
        val page = AssetPage(listOf(summary("B", "2023-11-14T20:00:00Z")), nextCursor = "n1", prevCursor = "p1")
        val refresh = KeysetPageMapper.map(key, page, 5, androidx.paging.LoadType.REFRESH)
        assertEquals(ListRemoteKeyEntity(key.value, "n1", false, 5), refresh.remoteKey)
        assertEquals(ListRemoteKeyEntity("filter:all@1700000000000#prev", "p1", false, 5), refresh.prevKey)
        val prepend = KeysetPageMapper.map(key, page.copy(prevCursor = null), 6, androidx.paging.LoadType.PREPEND)
        assertNull(prepend.remoteKey)
        assertEquals(true, prepend.prevKey!!.endReached)
        assertNull(KeysetPageMapper.map(key, page, 7, androidx.paging.LoadType.APPEND).prevKey)
    }

    @Test
    fun mediator_anchoredRefreshIsNotTheEndWhileNewerItemsExist_andPrependFollowsPrevCursor() = runTest {
        val store = FakeStore()
        val key = AssetListKey(AssetFilter.ALL, anchorMs = 1_700_000_000_000)
        val requests = mutableListOf<PageRequest>()
        val mediator = AssetRemoteMediator(key, store, { request, _ ->
            requests += request
            when (request) {
                is PageRequest.Top -> AssetPage(listOf(summary("B", "2023-11-14T20:00:00Z")), nextCursor = null, prevCursor = "p1")
                is PageRequest.Newer -> AssetPage(listOf(summary("C", "2023-11-15T20:00:00Z")), prevCursor = null)
                is PageRequest.Older -> error("no older items")
            }
        })
        val refresh = mediator.load(LoadType.REFRESH, emptyState) as RemoteMediator.MediatorResult.Success
        assertFalse("newer items exist: not the end of both directions", refresh.endOfPaginationReached)
        val append = mediator.load(LoadType.APPEND, emptyState) as RemoteMediator.MediatorResult.Success
        assertTrue(append.endOfPaginationReached)
        val prepend = mediator.load(LoadType.PREPEND, emptyState) as RemoteMediator.MediatorResult.Success
        assertTrue(prepend.endOfPaginationReached)
        assertEquals(listOf(PageRequest.Top("2023-11-14T22:13:20Z"), PageRequest.Newer("p1")), requests)
        assertEquals(listOf("B", "C"), store.members[key.value])
    }

    @Test
    fun mapper_parsesOffsetsAndToleratesGarbage() {
        assertEquals(KeysetPageMapper.parseInstantMs("2026-11-25T19:00:00Z"), KeysetPageMapper.parseInstantMs("2026-11-25T20:00:00+01:00"))
        assertEquals(0L, KeysetPageMapper.parseInstantMs("yesterday"))
    }

    @Test
    fun mediator_refreshThenAppendFollowsCursorUntilEnd() = runTest {
        val store = FakeStore()
        val calls = mutableListOf<String?>()
        val pages = mapOf<String?, AssetPage>(
            null to AssetPage(listOf(summary("3", "2026-11-25T00:00:03Z"), summary("2", "2026-11-25T00:00:02Z")), "k1"),
            "k1" to AssetPage(listOf(summary("1", "2026-11-25T00:00:01Z")), null),
        )
        val mediator = AssetRemoteMediator(AssetListKey(AssetFilter.ALL), store, { request, limit ->
            val cursor = (request as? PageRequest.Older)?.cursor
            // REFRESH pages are small (fast first paint); APPEND pages use the hub maximum.
            assertEquals(if (cursor == null) 200 else 500, limit)
            calls += cursor
            pages.getValue(cursor)
        }, clock = { 1_000 })

        assertEquals(RemoteMediator.InitializeAction.LAUNCH_INITIAL_REFRESH, mediator.initialize())

        val refresh = mediator.load(LoadType.REFRESH, emptyState) as RemoteMediator.MediatorResult.Success
        assertFalse(refresh.endOfPaginationReached)
        assertTrue(store.saved.last().second)

        val append = mediator.load(LoadType.APPEND, emptyState) as RemoteMediator.MediatorResult.Success
        assertTrue(append.endOfPaginationReached)
        assertFalse(store.saved.last().second)

        val afterEnd = mediator.load(LoadType.APPEND, emptyState) as RemoteMediator.MediatorResult.Success
        assertTrue(afterEnd.endOfPaginationReached)

        val prepend = mediator.load(LoadType.PREPEND, emptyState) as RemoteMediator.MediatorResult.Success
        assertTrue(prepend.endOfPaginationReached)

        assertEquals(listOf(null, "k1"), calls)
        assertEquals(listOf("3", "2", "1"), store.members["filter:all"])
    }

    @Test
    fun mediator_skipsRefreshWhenCacheFresh() = runTest {
        val store = FakeStore()
        store.keys["filter:all"] = ListRemoteKeyEntity("filter:all", "k", false, refreshedAtMs = 1_000)
        val mediator = AssetRemoteMediator(AssetListKey(AssetFilter.ALL), store, { _, _ -> error("no call") },
            clock = { 1_000 + 60_000 }, cacheTimeoutMs = 15 * 60_000L)
        assertEquals(RemoteMediator.InitializeAction.SKIP_INITIAL_REFRESH, mediator.initialize())
    }

    @Test
    fun mediator_networkErrorKeepsCache() = runTest {
        val store = FakeStore()
        store.members["filter:all"] = mutableListOf("cached")
        val mediator = AssetRemoteMediator(AssetListKey(AssetFilter.ALL), store, { _, _ -> throw IOException("offline") })
        val result = mediator.load(LoadType.REFRESH, emptyState)
        assertTrue(result is RemoteMediator.MediatorResult.Error)
        assertEquals(listOf("cached"), store.members["filter:all"])
    }

    @Test
    fun mediator_purgesBeforeEveryRefresh_syncsBeforeEverySave_localCheckAfter_and423IsATypedError() = runTest {
        val order = mutableListOf<String>()
        val inner = FakeStore()
        val store = object : AssetPageStore {
            override suspend fun remoteKey(listKey: String) = inner.remoteKey(listKey)
            override suspend fun savePage(page: MappedPage, replace: Boolean) {
                order += "save"
                inner.savePage(page, replace)
            }
        }
        var expired = false
        val mediator = AssetRemoteMediator(
            AssetListKey(AssetFilter.ALL), store,
            fetch = { request, _ ->
                if (expired) throw app.cloudbridge.android.core.network.VisibilityExpiredException()
                val cursor = (request as? PageRequest.Older)?.cursor
                order += "fetch:$cursor"
                AssetPage(listOf(summary("1", "2026-11-25T00:00:01Z")), if (cursor == null) "k1" else null)
            },
            beforeRefresh = { order += "purge" },
            beforeSave = { order += "sync" },
            afterSave = { _ -> order += "local-check" },
        )
        mediator.load(LoadType.REFRESH, emptyState)
        mediator.load(LoadType.APPEND, emptyState)
        mediator.load(LoadType.REFRESH, emptyState)
        // The revocation sync (network) runs between fetch and save, never after the save.
        assertEquals(
            listOf(
                "purge", "fetch:null", "sync", "save", "local-check",
                "fetch:k1", "sync", "save", "local-check",
                "purge", "fetch:null", "sync", "save", "local-check",
            ),
            order,
        )

        expired = true
        val result = mediator.load(LoadType.REFRESH, emptyState) as RemoteMediator.MediatorResult.Error
        assertTrue(result.throwable is app.cloudbridge.android.core.network.VisibilityExpiredException)
    }

    @Test
    fun mediator_dropsPurgedIdsFromFetchedPages_andHandsTheSavedIdsToAfterSave_NEW4() = runTest {
        val store = FakeStore()
        val purged = setOf("2")
        val handed = mutableListOf<Set<String>>()
        val mediator = AssetRemoteMediator(
            AssetListKey(AssetFilter.ALL), store,
            fetch = { _, _ ->
                AssetPage(listOf(summary("3", "2026-11-25T00:00:03Z"), summary("2", "2026-11-25T00:00:02Z"), summary("1", "2026-11-25T00:00:01Z")), null)
            },
            afterSave = { ids -> handed += ids },
            isPurged = { it in purged },
        )
        mediator.load(LoadType.REFRESH, emptyState)
        assertEquals("a purged id never reaches Room", listOf("3", "1"), store.members["filter:all"])
        assertEquals(listOf(setOf("3", "1")), handed)
    }
}
