package com.folzy.sonar.features.search

import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import com.folzy.sonar.core.search.Autocomplete
import com.folzy.sonar.features.menus.TrackMenuAction
import com.folzy.sonar.features.menus.TrackMenuLogic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import org.junit.Test

class TrackVersionLookupTest {
    private val source = Track("sc:1", "Title (Radio Edit)", "Artist")
    private val withoutLabel = source.copy(ref = "sc:2", title = "Title", explicit = false)
    private val marked = source.copy(ref = "sc:3", title = "Title", explicit = true)
    private val unavailable = source.copy(ref = "sc:4", title = "Title", available = false)
    private val sc = MusicCore.Status(soundCloud = ServiceAccount(name = "A"))
    private val both = sc.copy(yandex = ServiceAccount(name = "B"))
    private class Store : SearchStore {
        override var source: Service? = null
        override var saved = emptyList<SavedSearch>()
        override var history = emptyList<String>()
    }

    @Test fun menuAcceptsOnlyTextWithBothNamesAndDoesNotGuessASuffixOrExplicitness() {
        val track = source.copy(artist = " Artist\t  Name  ", title = "Title (Radio Edit) ")
        assertEquals("Artist Name Title (Radio Edit)", TrackVersionLookup.query(track))
        assertEquals(TrackVersionLookup.query(track), TrackVersionLookup.query(track.copy(explicit = true)))
        assertTrue(TrackMenuAction.FindVersions in TrackMenuLogic.actions(track, false))
        assertTrue(TrackMenuAction.FindVersions in TrackMenuLogic.actions(track.copy(available = false), false))
        for (invalid in listOf(track.copy(title = "  "), track.copy(artist = ""),
            track.copy(title = "https://example.test/a"), track.copy(artist = "soundcloud.com/fake"),
            track.copy(title = "spotify:track:abc"), track.copy(title = "sonar:private"),
            track.copy(title = "a".repeat(513)))) {
            assertNull(TrackVersionLookup.query(invalid))
            assertTrue(TrackMenuAction.FindVersions !in TrackMenuLogic.actions(invalid, false))
        }
        assertEquals(512, TrackVersionLookup.query(track.copy(artist = "a", title = "b".repeat(510)))?.length)
    }

    @Test fun menuUsesNormalSearchAndChoiceIsExplicitWithBothKindsOfMetadata() = runBlocking {
        val session = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val requests = mutableListOf<Pair<String, Service>>()
            val backend = object : SearchBackend {
                override suspend fun tracks(query: String, service: Service): List<Track> {
                    requests += query to service
                    return listOf(withoutLabel, marked, marked, unavailable)
                }
                override suspend fun more(query: String, service: Service) = SearchResults()
            }
            val store = Store()
            val search = SearchController(session, backend, store, MutableStateFlow(both), debounceMs = 0)
            search.setQuery("old", immediately = true)
            withTimeout(3000) { search.state.first { it.query == "old" && !it.loading } }
            search.applyFilters(search.state.value, SearchFilters(year = 2025), Service.Soundcloud, save = false)
            assertTrue(TrackMenuAction.FindVersions in TrackMenuLogic.actions(source, false))
            assertTrue(search.findVersions(source))
            val found = withTimeout(3000) { search.state.first { it.versionLookup && !it.loading } }
            assertEquals("Artist Title (Radio Edit)", found.query)
            assertEquals(SearchKind.Tracks, found.kind)
            assertFalse(found.filters.active)
            assertEquals(listOf(withoutLabel, marked, unavailable), found.tracks)
            assertTrue(store.history.isEmpty()) // searching did not select anything
            var chosen: Track? = null
            search.openTrackResult(found, found.tracks, -1, { false }) { chosen = marked }
            search.openTrackResult(found, found.tracks, 2, { false }) { chosen = unavailable }
            search.openTrackResult(found, found.tracks, 1, { it == marked.ref }) { chosen = marked }
            search.openTrackResult(found, listOf(marked.copy(ref = "sc:99")), 0, { false }) { chosen = marked }
            assertNull(chosen)
            assertTrue(store.history.isEmpty())
            search.openTrackResult(found, found.tracks, 1, { false }) { chosen = found.tracks[1] }
            assertEquals(marked, chosen)
            search.cycleService()
            withTimeout(3000) { search.state.first { it.service == Service.Yandex && !it.loading } }
            assertEquals("Artist Title (Radio Edit)" to Service.Yandex, requests.last())
            search.setQuery("Artist Title")
            withTimeout(3000) { search.state.first { it.query == "Artist Title" && !it.loading } }
            assertTrue(search.state.value.versionLookup)
            assertEquals("Artist Title" to Service.Yandex, requests.last())
            search.setQuery("https://example.test/token")
            assertTrue(search.state.value.body is SearchBody.Failed)
            assertEquals("Artist Title" to Service.Yandex, requests.last())
            val count = requests.size
            val history = store.history.toList()
            search.submit()
            search.cycleService()
            search.setKind(SearchKind.All)
            search.setQuery(search.state.value.query, immediately = true)
            search.remember(search.state.value.query)
            assertNull(search.suggestion(search.state.value.query))
            search.accept(Autocomplete.Suggestion(full = "https://example.test/token", tail = "token", relayout = false))
            assertTrue(search.state.value.versionLookup)
            assertTrue(search.state.value.body is SearchBody.Failed)
            assertEquals(count, requests.size)
            assertEquals(history, store.history)
            for (url in listOf("https://music.apple.com/us/album/demo/991", "vk.com/music/playlist/-1_2", "deezer.com", "music.apple.com")) {
                search.setQuery(url)
                search.submit()
                assertTrue(search.state.value.body is SearchBody.Failed)
                assertTrue(search.state.value.versionLookup)
                assertEquals(count, requests.size)
                assertEquals(history, store.history)
            }
        } finally { session.cancel() }
    }

    @Test fun offlineDisconnectedOrChangedOwnerNeverGetsAnAutomaticSearchOrLateResult() = runBlocking {
        val session = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            var owner = true
            val status = MutableStateFlow(MusicCore.Status())
            val offline = MutableStateFlow(false)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            var calls = 0
            val backend = object : SearchBackend {
                override suspend fun tracks(query: String, service: Service): List<Track> = withContext(NonCancellable) {
                    calls++
                    entered.complete(Unit)
                    release.await()
                    finished.complete(Unit)
                    listOf(marked)
                }
                override suspend fun more(query: String, service: Service) = SearchResults()
            }
            val search = SearchController(session, backend, Store(), status, offline = offline, withOwner = { if (owner) it() })
            assertFalse(search.findVersions(source))
            status.value = sc
            withTimeout(3000) { search.state.first { it.available.isNotEmpty() } }
            offline.value = true
            assertFalse(search.findVersions(source))
            withTimeout(3000) { search.state.first { it.offline } }
            offline.value = false
            withTimeout(3000) { search.state.first { !it.offline } }
            owner = false
            assertFalse(search.findVersions(source))
            assertEquals(0, calls)
            owner = true
            assertTrue(search.findVersions(source))
            withTimeout(3000) { entered.await() }
            status.value = MusicCore.Status()
            val disconnected = withTimeout(3000) { search.state.first { it.versionLookup && !it.loading } }
            assertEquals("Подключи сервис", disconnected.error)
            owner = false
            release.complete(Unit)
            withTimeout(3000) { finished.await() }
            assertTrue(search.state.value.tracks.isEmpty())
            assertEquals(1, calls) // no guest fallback on disconnect
            var chosen = false
            search.openResult(disconnected) { chosen = true }
            assertFalse(chosen)
        } finally { session.cancel() }
    }
}
