package com.folzy.sonar.features.search

import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.CatalogBrand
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
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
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

    @Test fun queryRemovesOnlyOneKnownTerminalCatalogLabelAfterValidatingRawMetadata() {
        for (suffix in listOf("(Clean)", "[cLeAn]", "(Censored)", "[CENSORED]", "(explicit)", "[Explicit]")) {
            val track = source.copy(title = "Title $suffix")
            assertEquals("Artist Title", TrackVersionLookup.query(track))
            assertEquals("Title $suffix", track.title)
            assertEquals("Artist Title", TrackVersionLookup.query(track.copy(explicit = true)))
        }
        for (title in listOf("Title [Radio Edit]", "Title (Remix)", "Title (Live)", "Title (Clean) [Live]", "(Clean)", "Title (Cleań)"))
            assertEquals("Artist $title", TrackVersionLookup.query(source.copy(title = title)))
        assertEquals("Artist Title (Explicit)", TrackVersionLookup.query(source.copy(title = "Title (Explicit) [Clean]")))
        assertEquals("Artist Title", TrackVersionLookup.query(source.copy(title = "Title[Clean]")))
        assertNull(TrackVersionLookup.query(source.copy(title = "https://example.test/a (Clean)")))
        assertNull(TrackVersionLookup.query(source.copy(artist = "a", title = "b".repeat(510) + " (Clean)")))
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

    @Test fun startsAtOriginalConnectedProviderAndKeepsOrdinarySourcePreference() = runBlocking {
        val session = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val requests = mutableListOf<Service>()
            val backend = object : SearchBackend {
                override suspend fun tracks(query: String, service: Service): List<Track> {
                    requests += service; return emptyList()
                }
                override suspend fun more(query: String, service: Service) = SearchResults()
            }
            val status = MutableStateFlow(both)
            val store = Store().apply { source = Service.Soundcloud }
            val search = SearchController(session, backend, store, status, debounceMs = 0)
            val ym = source.copy(ref = "ym:99")
            assertTrue(search.findVersions(ym))
            withTimeout(3000) { search.state.first { it.versionLookup && !it.loading } }
            assertEquals(listOf(Service.Yandex), requests)
            assertEquals(Service.Soundcloud, store.source)
            search.cycleService()
            withTimeout(3000) { search.state.first { it.service == Service.Soundcloud && !it.loading } }
            search.cycleService()
            withTimeout(3000) { search.state.first { it.service == Service.Yandex && !it.loading } }
            assertEquals(Service.Soundcloud, store.source)
            search.setQuery("")
            assertEquals(Service.Soundcloud, search.state.value.service)
            assertFalse(search.state.value.versionLookup)
            status.value = sc
            withTimeout(3000) { search.state.first { it.available == listOf(Service.Soundcloud) } }
            val previousCount = requests.size
            assertTrue(search.findVersions(ym))
            val disconnected = withTimeout(3000) { search.state.first { it.versionLookup && !it.loading } }
            assertEquals(Service.Yandex, disconnected.service)
            assertEquals("Подключи сервис", disconnected.error)
            assertEquals(previousCount, requests.size)
            search.cycleService()
            withTimeout(3000) { search.state.first { it.service == Service.Soundcloud && !it.loading } }
            assertEquals(Service.Soundcloud, requests.last())
            assertEquals(previousCount + 1, requests.size)
        } finally { session.cancel() }
    }

    @Test fun normalCatalogPasteAndMalformedPrivateLinksAreNeitherSearchedNorPersisted() = runBlocking {
        val session = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val values = listOf("VK.COM/music/playlist/-1_2?access_key=synthetic",
                "https://vk.com /music/playlist/-1_2?access_key=synthetic", "vk.com", "DEEZER.COM/album/1",
                "music.apple.com", "https://vk.com/music/playlist/-1_2?access_key=synthetic text")
            val backend = object : SearchBackend {
                override suspend fun tracks(query: String, service: Service): List<Track> = error("Catalog link must not reach provider search")
                override suspend fun more(query: String, service: Service): SearchResults = error("Catalog link must not reach provider search")
            }
            val store = Store().apply { history = listOf("Ordinary song") }
            val search = SearchController(session, backend, store, MutableStateFlow(both), debounceMs = 0)
            for (value in values) {
                search.setQuery(value, immediately = true)
                search.submit()
                assertFalse(search.state.value.loading)
                assertEquals(listOf("Ordinary song"), store.history)
                assertFalse(SavedSearch(value, Service.Yandex, SearchKind.Tracks, false, SearchFilters()).valid)
            }
            assertEquals(listOf("Ordinary song"), SearchHistory.decode(values.joinToString("\n") + "\nOrdinary song"))
            assertEquals("Ordinary song", SearchHistory.encode(listOf("Ordinary song") + values))
            val states = listOf(SearchState(query = "Ordinary song")) + values.map { SearchState(query = it) }
            assertEquals(listOf("Ordinary song" to false, "" to false), states.asFlow().restoreFields().toList())
        } finally { session.cancel() }
    }

    @Test fun restoreFlowNeverPersistsCatalogQueriesOrObservesTransientResults() = runBlocking {
        val ordinary = SearchState(query = "ordinary")
        val catalog = ordinary.copy(query = "metadata only", catalog = CatalogBrand.Apple)
        val local = SearchState(query = "local", offline = true)
        val fresh = SearchState(query = "fresh")
        val frames = listOf(
            ordinary, ordinary.copy(loading = true), ordinary.copy(error = "temporary"),
            ordinary.copy(tracks = listOf(source)), catalog,
            catalog.copy(catalogKind = CatalogKind.Album),
            catalog.copy(query = "different metadata", catalog = CatalogBrand.Deezer),
            SearchState(query = "https://music.apple.com/us/song/-/42"),
            local, local.copy(loading = true), fresh,
            fresh.copy(versionLookup = true), fresh.copy(versionLookup = true, error = "temporary"),
        )
        assertEquals(
            listOf("ordinary" to false, "" to false, "local" to true, "fresh" to false, "" to false),
            frames.asFlow().restoreFields().toList(),
        )
    }

    @Test fun changingAccountAtTheSameProviderRejectsOldDisplayedAndPendingVersions() = runBlocking {
        val session = CoroutineScope(coroutineContext + SupervisorJob())
        val release = CompletableDeferred<Unit>()
        try {
            val a = MusicCore.Status(yandex = ServiceAccount(name = "A", uid = "10"), yandexSession = 1)
            // Даже та же карточка аккаунта могла выйти и снова войти между кадрами StateFlow.
            val b = a.copy(yandexSession = 3)
            val c = MusicCore.Status(yandex = ServiceAccount(name = "C", uid = "12"), yandexSession = 4)
            val status = MutableStateFlow(a)
            val pending = CompletableDeferred<Unit>()
            val old = marked.copy(ref = "ym:1")
            val fresh = marked.copy(ref = "ym:2")
            var requests = 0
            val backend = object : SearchBackend {
                override suspend fun tracks(query: String, service: Service): List<Track> = when (++requests) {
                    1 -> listOf(old)
                    2 -> withContext(NonCancellable) {
                        pending.complete(Unit)
                        release.await()
                        listOf(old)
                    }
                    else -> listOf(fresh)
                }
                override suspend fun more(query: String, service: Service) = SearchResults()
            }
            val store = Store()
            val search = SearchController(session, backend, store, status)
            assertTrue(search.findVersions(old))
            val displayed = withTimeout(3000) { search.state.first { it.versionLookup && !it.loading } }
            assertEquals(listOf(old), displayed.tracks)
            status.value = b
            var played = false
            search.openTrackResult(displayed, displayed.tracks, 0, { false }) { played = true }
            assertFalse(played)
            assertFalse(search.current(displayed))
            withTimeout(3000) { pending.await() }
            status.value = c
            val result = withTimeout(3000) { search.state.first { it.tracks == listOf(fresh) } }
            release.complete(Unit)
            assertTrue(search.current(result))
            assertEquals(listOf(fresh), search.state.value.tracks)
            assertEquals(3, requests)
            assertTrue(store.history.isEmpty())
        } finally { release.complete(Unit); session.cancel() }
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
