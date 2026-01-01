// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.search

import app.cloudbridge.android.core.data.photos.PhotoSearch
import app.cloudbridge.android.core.data.photos.SearchPage
import app.cloudbridge.android.core.data.photos.SearchSuggestions
import app.cloudbridge.android.core.data.photos.SearchTerm
import app.cloudbridge.android.core.network.SearchQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneId

/** What the search screen sends, and that nothing is searched or suggested while photos are blocked. */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class FakeSearch : PhotoSearch {
        var suggestionCalls = 0
        override suspend fun search(query: SearchQuery, cursor: String?, limit: Int) = SearchPage(emptyList(), null)
        override suspend fun suggestions(): SearchSuggestions {
            suggestionCalls++
            return SearchSuggestions(cameras = listOf(SearchTerm("SynthCam", "SynthCam")))
        }
        override fun thumbUrl(id: String): String? = null
    }

    private val rome = ZoneId.of("Europe/Rome")

    @Test
    fun filters_mapToTheHubParameters_yearAsALocalCalendarRange() {
        val q = SearchFilters(text = "beach", mediaType = "video", favorites = true, withLocation = true, year = 2025, albumId = "alb1").toQuery(rome)
        assertEquals("beach", q.text)
        assertEquals("video", q.mediaType)
        assertTrue(q.favoritesOnly && q.hasLocation)
        assertEquals("2024-12-31T23:00:00Z", q.from)
        assertEquals("2025-12-31T23:00:00Z", q.to)
        assertEquals("alb1", q.albumId)
        assertTrue(SearchFilters().isEmpty)
        assertTrue(SearchFilters(text = "   ").isEmpty)
    }

    @Test
    fun suggestionTerms_areAppendedOnce_phrasesStayQuoted() {
        val f = SearchFilters(text = "2025").withTerm("\"iPhone 15 Pro\"").withTerm("Synthville").withTerm("\"New Synth\"")
        assertEquals("2025 \"iPhone 15 Pro\" Synthville \"New Synth\"", f.text)
        assertEquals(f, f.withTerm("\"iphone 15 pro\""))
        assertEquals(f, f.withTerm("synthville"))
        assertEquals(listOf("a", "\"b c\"", "d"), SearchSuggestions.terms("a \"b   c\" d"))
        assertEquals("\"Synth Camera 2\"", SearchSuggestions.phrase("Synth \"Camera\" 2"))
        assertEquals("X100", SearchSuggestions.phrase("X100"))
    }

    @Test
    fun activeQuery_isDebounced_nullWhenEmpty_andNullWhileBlocked() = runTest(dispatcher) {
        val blocked = MutableStateFlow(false)
        val vm = SearchViewModel(FakeSearch(), blocked, zone = { rome }, debounceMs = 300)
        runCurrent()
        assertNull(vm.activeQuery.value)

        vm.setText("synth")
        advanceTimeBy(100); runCurrent()
        assertNull("still typing", vm.activeQuery.value)
        advanceTimeBy(300); runCurrent()
        assertEquals("synth", vm.activeQuery.value?.text)

        blocked.value = true
        runCurrent()
        assertNull("blocked: nothing is searched and results are dropped", vm.activeQuery.value)

        blocked.value = false
        runCurrent()
        assertEquals("synth", vm.activeQuery.value?.text)

        vm.clear()
        advanceTimeBy(400); runCurrent()
        assertNull(vm.activeQuery.value)
    }

    @Test
    fun suggestions_loadOnlyWhileAllowed_andAreClearedWhenBlocked() = runTest(dispatcher) {
        val search = FakeSearch()
        val blocked = MutableStateFlow(true)
        val vm = SearchViewModel(search, blocked)
        runCurrent()
        assertEquals(0, search.suggestionCalls)
        assertTrue(vm.suggestions.value.cameras.isEmpty())

        blocked.value = false
        runCurrent()
        assertEquals(1, search.suggestionCalls)
        assertEquals("SynthCam", vm.suggestions.value.cameras.single().term)

        blocked.value = true
        runCurrent()
        assertTrue(vm.suggestions.value.cameras.isEmpty())
    }

    @Test
    fun chips_toggle() = runTest(dispatcher) {
        val vm = SearchViewModel(FakeSearch(), MutableStateFlow(false))
        vm.toggleMediaType("image"); vm.toggleMediaType("image")
        assertNull(vm.filters.value.mediaType)
        vm.toggleYear(2024)
        assertEquals(2024, vm.filters.value.year)
        vm.setAlbum("alb1", "Synthetic trip")
        assertEquals("Synthetic trip", vm.filters.value.albumTitle)
        vm.setAlbum(null, "ignored")
        assertNull(vm.filters.value.albumTitle)
    }
}
