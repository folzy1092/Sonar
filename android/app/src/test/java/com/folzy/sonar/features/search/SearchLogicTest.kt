package com.folzy.sonar.features.search

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SearchLogicTest {
    @Test
    fun restoreFieldsIgnoresLoadingAndIntermediateResults() = runTest {
        val loading = SearchState(query = "studio", loading = true)
        val results = (1..60).map { loading.copy(tracks = List(it) { index -> Track(ref = "sc:$index", title = "Synthetic", artist = "Test") }) }
        val sequence = listOf(loading) + results + listOf(loading.copy(loading = false, error = "network"), SearchState(query = "studio", offline = true), SearchState())
        assertEquals(64, sequence.size)
        assertEquals(listOf("studio" to false, "studio" to true, "" to false), sequence.asFlow().restoreFields().toList())
    }

    @Test
    fun lateSearchFrameCannotEraseNewTyping() {
        val input = "SonarStudioExample0123456789"
        for (index in 1..input.length) {
            val typed = input.take(index)
            assertFalse(applySearchQuery(typed, input.take(index - 1), typed))
            assertFalse(applySearchQuery(typed, typed, typed))
        }
        assertFalse(applySearchQuery("", "Alpine", ""))
        assertTrue(applySearchQuery("Al", "Alpine", "Alpine"))
        assertTrue(applySearchQuery("Alpine", "", ""))
    }

    private val none = MusicCore.Status()
    private val sc = MusicCore.Status(soundCloud = ServiceAccount(name = "a"))
    private val both = MusicCore.Status(soundCloud = ServiceAccount(name = "a"), yandex = ServiceAccount(name = "b"))
    private val yandexOnly = MusicCore.Status(yandex = ServiceAccount(name = "b"))
    private val track = Track(ref = "sct:1", title = "T", artist = "A")

    @Test
    fun `without accounts search goes to soundcloud and asks to connect`() {
        assertTrue(SearchSources.needsConnect(none))
        assertEquals(Service.Soundcloud, SearchSources.pick(null, none))
        assertEquals(Service.Soundcloud, SearchSources.pick(Service.Yandex, none))
        assertFalse(SearchSources.needsConnect(sc))
    }

    @Test
    fun `saved service is kept while connected`() {
        assertEquals(Service.Yandex, SearchSources.pick(Service.Yandex, both))
        assertEquals(Service.Soundcloud, SearchSources.pick(null, both))
    }

    @Test
    fun `saved service that was disconnected gives way to the first connected`() {
        assertEquals(Service.Yandex, SearchSources.pick(Service.Soundcloud, yandexOnly))
    }

    @Test
    fun `next cycles through connected services only`() {
        assertEquals(Service.Yandex, SearchSources.next(Service.Soundcloud, both))
        assertEquals(Service.Soundcloud, SearchSources.next(Service.Yandex, both))
        assertEquals(Service.Soundcloud, SearchSources.next(Service.Soundcloud, sc))
        assertEquals(Service.Soundcloud, SearchSources.next(Service.Soundcloud, none))
    }

    @Test
    fun `body follows query error and counts`() {
        assertEquals(SearchBody.Idle, SearchState().body)
        assertEquals(SearchBody.Idle, SearchState(query = "  ").body)
        assertEquals(SearchBody.Loading, SearchState(query = "q", loading = true).body)
        assertEquals(SearchBody.Empty, SearchState(query = "q").body)
        assertEquals(SearchBody.Results, SearchState(query = "q", tracks = listOf(track)).body)
        assertEquals(SearchBody.Results, SearchState(query = "q", tracks = listOf(track), loading = true).body)
        assertEquals(SearchBody.Failed("нет сети"), SearchState(query = "q", error = "нет сети").body)
    }

    @Test
    fun `an error wins over stale results`() {
        val state = SearchState(query = "q", tracks = listOf(track), error = "сбой")

        assertIs<SearchBody.Failed>(state.body)
    }

    @Test
    fun `count depends on the chosen kind`() {
        val more = SearchResults(artists = listOf(Artist("sca:1", "A")), albums = listOf(Album("yma:1", "T", "A"), Album("yma:2", "U", "A")))
        val state = SearchState(query = "q", tracks = listOf(track), more = more)

        assertEquals(4, state.count(SearchKind.All))
        assertEquals(1, state.count(SearchKind.Tracks))
        assertEquals(2, state.count(SearchKind.Albums))
        assertEquals(1, state.count(SearchKind.Artists))
        assertEquals(SearchBody.Empty, state.copy(kind = SearchKind.Artists, more = SearchResults()).body)
    }

    @Test
    fun `history puts the newest first without repeats`() {
        val list = SearchHistory.remember(listOf("a", "b", "c"), " b ")

        assertEquals(listOf("b", "a", "c"), list)
    }

    @Test
    fun `history ignores blanks and links`() {
        val base = listOf("a")

        assertEquals(base, SearchHistory.remember(base, "   "))
        assertEquals(base, SearchHistory.remember(base, "https://soundcloud.com/x/y"))
    }

    @Test
    fun `history is limited`() {
        var list = emptyList<String>()
        repeat(SearchHistory.LIMIT + 5) { list = SearchHistory.remember(list, "q$it") }

        assertEquals(SearchHistory.LIMIT, list.size)
        assertEquals("q${SearchHistory.LIMIT + 4}", list.first())
    }

    @Test
    fun `history forgets one item and survives encode and decode`() {
        val list = listOf("radiohead", "oasis", "blur")

        assertEquals(listOf("radiohead", "blur"), SearchHistory.forget(list, "oasis"))
        assertEquals(list, SearchHistory.decode(SearchHistory.encode(list)))
        assertEquals(emptyList(), SearchHistory.decode(null))
        assertEquals(listOf("a", "b"), SearchHistory.decode("a\n\n b \n"))
    }
}
