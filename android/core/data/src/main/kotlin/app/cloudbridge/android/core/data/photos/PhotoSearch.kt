// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.network.SearchQuery
import app.cloudbridge.android.core.network.model.AssetDetail

/** One page of §9 search results, already filtered against ids purged in this session. */
data class SearchPage(val items: List<AssetEntity>, val nextCursor: String?)

/** A suggestion chip: a label and the search term it adds (the hub matches it as camera, place, keyword, …). */
data class SearchTerm(val label: String, val term: String)

/**
 * Chips for the search screen, built **on the phone** from what it has already seen (offline details and the album
 * list). Nothing is sent anywhere to build them. Terms are the words §9 understands: cameras and places match as
 * substrings / gazetteer names, keywords as subtype and filter names.
 */
data class SearchSuggestions(
    val cameras: List<SearchTerm> = emptyList(),
    val places: List<SearchTerm> = emptyList(),
    val albums: List<AlbumEntity> = emptyList(),
    val keywords: List<SearchTerm> = KEYWORDS,
    /** Years that have photos (from the cached month summary), newest first. */
    val years: List<Int> = emptyList(),
) {
    companion object {
        const val MAX_CHIPS = 8

        /** §9 keywords, in the order Apple Photos lists the media types. */
        val KEYWORDS: List<SearchTerm> = listOf(
            SearchTerm("Selfies", "selfies"),
            SearchTerm("Live Photos", "live"),
            SearchTerm("Portrait", "portrait"),
            SearchTerm("Panoramas", "panoramas"),
            SearchTerm("Slo-mo", "slomo"),
            SearchTerm("Time-lapse", "timelapse"),
            SearchTerm("Cinematic", "cinematic"),
            SearchTerm("Bursts", "bursts"),
            SearchTerm("Screenshots", "screenshots"),
            SearchTerm("Screen recordings", "screen_recordings"),
            SearchTerm("Animated", "animated"),
            SearchTerm("Long exposure", "long_exposures"),
            SearchTerm("RAW", "raw"),
            SearchTerm("Edited", "edited"),
        )

        fun from(details: List<AssetDetail>, albums: List<AlbumEntity>, years: Collection<Int> = emptyList()): SearchSuggestions {
            val cameras = details.mapNotNull { cameraLabel(it.exif?.make, it.exif?.model) }
                .groupingBy { it }.eachCount().entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(MAX_CHIPS).map { SearchTerm(it.key, phrase(it.key)) }
            val places = details.mapNotNull { d -> d.place?.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } }
                .groupingBy { it }.eachCount().entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(MAX_CHIPS).map { SearchTerm(it.key, phrase(it.key)) }
            val userAlbums = albums.filter { it.kind == "album" || it.kind == "shared" }
                .sortedByDescending { it.count }.take(MAX_CHIPS)
            return SearchSuggestions(cameras, places, userAlbums, years = years.filter { it in 1900..2100 }.distinct().sortedDescending())
        }

        /**
         * One §9 term: a label with spaces is quoted so the hub keeps it together (`"New Delta"` is one place, and
         * `"iPhone 15 Pro"` one camera substring). Quotes inside the label are dropped.
         */
        fun phrase(label: String): String {
            val clean = label.replace("\"", "").trim()
            return if (clean.any { it.isWhitespace() }) "\"$clean\"" else clean
        }

        /** Splits search text into §9 terms: whitespace separates, double quotes keep words together. */
        fun terms(text: String): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            var quoted = false
            fun flush() {
                val t = cur.toString().trim().replace(Regex("\\s+"), " ")
                if (t.isNotEmpty()) out += if (quoted && t.any { it.isWhitespace() }) "\"$t\"" else t
                cur.clear()
            }
            for (ch in text) {
                when {
                    ch == '"' -> { flush(); quoted = !quoted }
                    ch.isWhitespace() && !quoted -> flush()
                    else -> cur.append(ch)
                }
            }
            flush()
            return out
        }

        /** "Apple iPhone 15 Pro" → "iPhone 15 Pro" (the model usually names the maker already). */
        fun cameraLabel(make: String?, model: String?): String? {
            val m = model?.trim().orEmpty()
            val k = make?.trim().orEmpty()
            val label = when {
                m.isEmpty() -> k
                k.isEmpty() || m.contains(k, ignoreCase = true) || k.equals("Apple", ignoreCase = true) -> m
                else -> "$k $m"
            }
            return label.takeIf { it.isNotEmpty() && it.length <= 64 }
        }
    }
}

/** What the search screen needs from the library (implemented by [PhotosRepository]; faked in tests). */
interface PhotoSearch {
    suspend fun search(query: SearchQuery, cursor: String?, limit: Int): SearchPage
    suspend fun suggestions(): SearchSuggestions
    /** Null while blocked or for a purged id. */
    fun thumbUrl(id: String): String?
}
