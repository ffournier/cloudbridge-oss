// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.network.AssetFilter

/**
 * What the grid header says about the current view (regression: a filtered view, e.g. "Recent", looked like the
 * whole library because no total was shown anywhere).
 *
 * - [count]: the number of items in this view when it is known exactly, else null. The library total is the sum of
 *   the hub's per-month counts, which exclude tombstoned (hidden) assets and are empty while visibility is blocked,
 *   so no count of unverified assets is ever shown. Album counts come from the hub the same way. The hub reports no
 *   totals for the other filters, so they show no number rather than a number of locally loaded items.
 * - [filtered]: true when the view is narrower than the whole library; the header then offers "Show all".
 */
internal data class GridScope(val title: String, val subtitle: String, val count: Long?, val filtered: Boolean) {
    companion object {
        /**
         * [albumId] drives the grid; [albums] may not contain it yet (cold start, refresh pending, album removed on
         * the hub). "Entire library" and the library total are only ever shown when [albumId] is null (review F1).
         */
        fun of(
            filter: AssetFilter,
            albumId: String?,
            albums: List<AlbumEntity>,
            months: Map<Pair<Int, Int>, Long>,
            /** (year, month) the whole-library list was jumped to with the timeline, or null. */
            anchor: Pair<Int, Int>? = null,
        ): GridScope {
            val libraryTotal = months.values.sum().takeIf { months.isNotEmpty() }
            val album = albumId?.let { id -> albums.firstOrNull { it.id == id } }
            return when {
                // A jumped list starts at the chosen month (newer items load when scrolling up): it is a position in
                // the library, not the whole library, so it never says "Entire library" and shows no total.
                anchor != null && albumId == null && filter == AssetFilter.ALL ->
                    GridScope("Photos", "From ${Timeline.label(anchor.first, anchor.second)}", null, filtered = true)
                albumId != null && album == null ->
                    GridScope("Album", if (filter == AssetFilter.ALL) "Album" else "${filter.label()} in this album", null, filtered = true)
                album != null && filter == AssetFilter.ALL ->
                    GridScope(album.title, "Album", album.count, filtered = true)
                album != null ->
                    GridScope(album.title, "${filter.label()} in this album", null, filtered = true)
                filter == AssetFilter.ALL ->
                    GridScope("Photos", "Entire library", libraryTotal, filtered = false)
                else ->
                    GridScope("Photos", filter.description(), null, filtered = true)
            }
        }

        internal fun AssetFilter.description(): String = when (this) {
            AssetFilter.ALL -> "Entire library"
            AssetFilter.FAVORITES -> "Filtered: favourites only"
            AssetFilter.VIDEOS -> "Filtered: videos only"
            AssetFilter.SCREENSHOTS -> "Filtered: screenshots only"
            AssetFilter.SELFIES -> "Filtered: selfies only"
            AssetFilter.RAW -> "Filtered: RAW only"
            AssetFilter.LIVE -> "Filtered: Live Photos only"
            AssetFilter.RECENT -> "Filtered: last 30 days only"
        }
    }
}
