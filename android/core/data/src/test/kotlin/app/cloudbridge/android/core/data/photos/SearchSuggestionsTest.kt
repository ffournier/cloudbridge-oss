// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.network.model.AssetDetail
import app.cloudbridge.android.core.network.model.Exif
import app.cloudbridge.android.core.network.model.Place
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Search suggestion chips, built on the phone from cached details and albums (synthetic names). */
class SearchSuggestionsTest {

    private fun detail(make: String?, model: String?, place: String?) = AssetDetail(
        id = "A1", createdAt = "2026-11-01T10:00:00Z", mediaType = "image",
        exif = Exif(make = make, model = model), place = place?.let { Place(name = it) },
    )

    @Test
    fun camerasAndPlaces_byFrequency_deduplicated_andCapped() {
        val details = List(3) { detail("Apple", "iPhone 15 Pro", "Synthville") } +
            List(2) { detail("SynthCorp", "X100", "Mocktown") } +
            detail(null, null, null) +
            (1..12).map { detail("Brand$it", "Model$it", "Place$it") }
        val s = SearchSuggestions.from(details, emptyList())
        assertEquals("iPhone 15 Pro", s.cameras[0].label)
        assertEquals("multi-word terms are quoted for §9", "\"iPhone 15 Pro\"", s.cameras[0].term)
        assertEquals("SynthCorp X100", s.cameras[1].label)
        assertEquals(SearchSuggestions.MAX_CHIPS, s.cameras.size)
        assertEquals(listOf("Synthville", "Mocktown"), s.places.take(2).map { it.term })
        assertEquals(SearchSuggestions.MAX_CHIPS, s.places.size)
    }

    @Test
    fun cameraLabel_avoidsRepeatingTheMaker() {
        assertEquals("iPhone 15", SearchSuggestions.cameraLabel("Apple", "iPhone 15"))
        assertEquals("Canon EOS R5", SearchSuggestions.cameraLabel("Canon", "Canon EOS R5"))
        assertEquals("SynthCorp X100", SearchSuggestions.cameraLabel("SynthCorp", "X100"))
        assertEquals("SynthCorp", SearchSuggestions.cameraLabel("SynthCorp", null))
        assertEquals(null, SearchSuggestions.cameraLabel(" ", ""))
    }

    @Test
    fun albumChips_areUserAndSharedAlbums_largestFirst() {
        val albums = listOf(
            AlbumEntity("s1", "Favorites", "smart", null, 500, null, 0, "favorites"),
            AlbumEntity("f1", "Trips", "folder", null, 0, null, 1),
            AlbumEntity("a1", "Synthetic trip", "album", "f1", 12, null, 2),
            AlbumEntity("a2", "Family", "shared", null, 40, null, 3),
        )
        assertEquals(listOf("a2", "a1"), SearchSuggestions.from(emptyList(), albums).albums.map { it.id })
    }

    @Test
    fun keywordTerms_areThoseTheHubUnderstands() {
        val hubKeywords = setOf(
            "selfies", "live", "portrait", "panoramas", "slomo", "timelapse", "cinematic", "bursts", "screenshots",
            "screen_recordings", "animated", "long_exposures", "raw", "edited",
        )
        assertTrue(SearchSuggestions.KEYWORDS.all { it.term in hubKeywords })
    }
}
