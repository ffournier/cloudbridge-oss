// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import androidx.paging.PagingSource
import androidx.paging.PagingState
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.SearchQuery
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * §9 search results, paged with the hub's keyset cursor. Network only: results are never written to Room, so a
 * purge only has to invalidate this source (the next load drops purged ids in [PhotoSearch.search]).
 */
class SearchPagingSource(private val search: PhotoSearch, private val query: SearchQuery) : PagingSource<String, AssetEntity>() {

    override suspend fun load(params: LoadParams<String>): LoadResult<String, AssetEntity> = try {
        val page = search.search(query, params.key, params.loadSize.coerceIn(1, 500))
        LoadResult.Page(page.items, prevKey = null, nextKey = page.nextCursor)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        LoadResult.Error(e)
    } catch (e: HubHttpException) {
        LoadResult.Error(e)
    } catch (e: IllegalStateException) {
        LoadResult.Error(e)
    } catch (e: kotlinx.serialization.SerializationException) {
        LoadResult.Error(e)
    }

    /** A refresh starts over from the newest result (keyset cursors can't be resumed in the middle). */
    override fun getRefreshKey(state: PagingState<String, AssetEntity>): String? = null
}
