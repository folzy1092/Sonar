package com.folzy.sonar.features.search

import com.folzy.sonar.core.importer.FakeImportBackend
import com.folzy.sonar.core.importer.ImportBackend
import com.folzy.sonar.core.history.PlayHistory
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.providers.ServicePlaylistSnapshot
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.features.library.ServiceListsCache
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.core.providers.ServiceAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SearchControllerTest {
    private class FakeBackend : SearchBackend {
        val calls = mutableListOf<String>()
        var failure: Exception? = null
        var moreFailure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null
        var duplicates = false
        var response: List<Track>? = null
        var moreResponse: SearchResults? = null

        override suspend fun tracks(query: String, service: Service): List<Track> {
            calls += "tracks:$query:${service.name}"
            gate?.await()
            failure?.let { throw it }
            response?.let { return it }
            val track = Track(ref = "sct:$query", title = query, artist = "A")
            return if (duplicates) listOf(track, track) else listOf(track)
        }

        override suspend fun more(query: String, service: Service): SearchResults {
            calls += "more:$query:${service.name}"
            moreFailure?.let { throw it }
            moreResponse?.let { return it }
            if (duplicates) {
                val artist = Artist("sca:1", query)
                val album = Album("sca:2", query, "A")
                return SearchResults(artists = listOf(artist, artist), albums = listOf(album, album))
            }
            return SearchResults(
                artists = listOf(Artist("sca:1", query)),
                albums = listOf(Album("sca:2", query, "A")),
            )
        }
    }

    private class MemoryStore(override var history: List<String> = emptyList(), override var source: Service? = null, override var saved: List<SavedSearch> = emptyList()) : SearchStore

    @Test
    fun explicitMetadataSourceSuspendsPlayableSearchAndRestoresItOnSelection() = runTest {
        val backend = FakeBackend()
        val store = MemoryStore()
        val offline = MutableStateFlow(false)
        val search = SearchController(backgroundScope, backend, store, MutableStateFlow(both), offline = offline)
        search.selectCatalog(CatalogBrand.Apple)
        search.setQuery("metadata", immediately = true)
        val staleTrack = search.state.value
        search.setCatalogKind(CatalogKind.Album)
        assertTrue(!search.currentCatalog(staleTrack))
        assertTrue(search.currentCatalog(search.state.value))
        runCurrent()
        assertTrue(backend.calls.isEmpty())
        assertEquals(CatalogBrand.Apple, search.state.value.catalog)
        assertEquals(CatalogKind.Album, search.state.value.catalogKind)
        search.setCatalogKind(CatalogKind.Playlist)
        assertEquals(CatalogKind.Album, search.state.value.catalogKind)
        search.selectCatalog(CatalogBrand.Deezer)
        search.setCatalogKind(CatalogKind.Playlist)
        assertEquals(CatalogKind.Playlist, search.state.value.catalogKind)
        search.selectCatalog(CatalogBrand.VK)
        assertEquals(CatalogBrand.Deezer, search.state.value.catalog)
        val staleCatalog = search.state.value
        search.selectService(Service.Yandex)
        assertTrue(!search.currentCatalog(staleCatalog))
        runCurrent()
        assertNull(search.state.value.catalog)
        assertTrue(backend.calls.contains("tracks:metadata:Yandex"))
        search.selectCatalog(CatalogBrand.Apple)
        offline.value = true
        runCurrent()
        assertNull(search.state.value.catalog)
    }

    @Test
    fun catalogPasteAndUnsupportedPrivateLinksNeverBecomeProviderSearches() = runTest {
        val backend = FakeBackend()
        val search = SearchController(backgroundScope, backend, MemoryStore(), MutableStateFlow(both))
        for (link in listOf("https://music.apple.com/us/album/demo/22?i=4", "https://deezer.com/album/43",
            "https://vk.com/music/playlist/-1_2?access_key=private")) {
            search.setQuery(link, immediately = true)
            search.submit()
            runCurrent()
            assertTrue(backend.calls.isEmpty()); assertTrue(search.state.value.history.isEmpty())
        }
    }

    @Test
    fun savedFiltersAndPositionSurviveReturnButNeverFollowAnotherQueryOrOwner() = runTest {
        val backend = FakeBackend()
        val store = MemoryStore()
        var active = true
        val search = SearchController(backgroundScope, backend, store, MutableStateFlow(both), withOwner = { if (active) it() })
        search.setQuery("Туман", immediately = true)
        runCurrent()
        val filters = SearchFilters(year = 2022, key = 0)
        search.applyFilters(search.state.value, filters, Service.Yandex, save = true)
        runCurrent()
        val saved = store.saved.single()
        val state = search.state.value
        assertEquals(SearchKind.Tracks, state.kind)
        assertEquals(saved, state.viewKey())
        assertEquals("tracks:Туман:Yandex", backend.calls.last())
        val position = SearchPosition(2, 70, 4)
        search.savePosition(state, position)
        assertEquals(position, search.position)
        search.setQuery("Свет", immediately = true)
        search.savePosition(state, position)
        assertEquals(SearchPosition(), search.position)
        search.restore(saved)
        runCurrent()
        assertEquals(saved, search.state.value.viewKey())
        active = false
        search.remove(saved)
        search.applyFilters(search.state.value, SearchFilters(), Service.Soundcloud, save = true)
        search.savePosition(search.state.value, position)
        assertTrue(!search.current(search.state.value))
        assertEquals(listOf(saved), store.saved)
        assertEquals(SearchPosition(), search.position)
        active = true
        search.remove(saved)
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun localSavedQueryCannotBeRestoredOverNetworkOrAfterRemoval() = runTest {
        val store = MemoryStore()
        val backend = FakeBackend()
        val offline = MutableStateFlow(true)
        val search = SearchController(backgroundScope, backend, store, MutableStateFlow(sc), offline = offline)
        search.setQuery("Только здесь", immediately = true)
        runCurrent()
        search.applyFilters(search.state.value, SearchFilters(localService = "sc"), Service.Soundcloud, true)
        val saved = store.saved.single()
        offline.value = false
        search.restore(saved)
        runCurrent()
        search.restore(saved)
        runCurrent()
        assertEquals("", search.state.value.query)
        assertTrue(backend.calls.isEmpty())
        offline.value = true
        runCurrent()
        search.remove(saved)
        search.restore(saved)
        assertEquals("", search.state.value.query)
    }

    private val sc = MusicCore.Status(soundCloud = ServiceAccount(name = "a"))
    private val both = MusicCore.Status(soundCloud = ServiceAccount(name = "a"), yandex = ServiceAccount(name = "b"))

    private fun controller(
        scope: TestScope,
        backend: FakeBackend = FakeBackend(),
        store: MemoryStore = MemoryStore(),
        status: MutableStateFlow<MusicCore.Status> = MutableStateFlow(sc),
    ) = SearchController(scope, backend, store, status)

    @Test
    fun switchingOwnerDuringImportAndSearchRejectsBothLateDeliveries() = runTest {
        for (searchFirst in listOf(true, false)) {
            val dir = Files.createTempDirectory("late-import-search").toFile()
            try {
                val direct = Executor { it.run() }
                val catalog = File(dir, "playlists.json")
                val log = File(dir, "listening.json")
                val store = PlaylistStore(catalog, writer = direct)
                val history = PlayHistory(log, writer = direct)
                val before = history.taste(emptyList())
                var owner = 1L
                val pendingSearch = CompletableDeferred<Unit>()
                val pendingImport = CompletableDeferred<Unit>()
                val source = FakeImportBackend(playlists = mapOf(
                    "scpl:a" to listOf(FakeImportBackend.soundCloud(1)),
                    "scpl:b" to listOf(FakeImportBackend.soundCloud(2)),
                ))
                var started = false
                val backend = object : ImportBackend by source {
                    override suspend fun playlist(ref: String): PlaylistContents = withContext(NonCancellable) {
                        if (ref == "scpl:a") {
                            started = true
                            pendingImport.await()
                        }
                        source.playlist(ref)
                    }
                }
                val cache = ServiceListsCache(this, backend, { owner }) { ServicePlaylistSnapshot() }
                val status = MutableStateFlow(both)
                val searchScope = TestScope(testScheduler)
                val oldSearch = FakeBackend().apply { gate = pendingSearch }
                val a = SearchController(searchScope, oldSearch, MemoryStore(), status, withOwner = { if (owner == 1L) it() })
                val oldDraft = cache.import(1)
                oldDraft.start("scpl:a")
                a.setQuery("private", immediately = true)
                runCurrent()
                assertTrue(started && oldSearch.calls.any { it.startsWith("tracks:private:") })

                owner++
                val recent = MemoryStore()
                val b = SearchController(searchScope, FakeBackend(), recent, status, withOwner = { if (owner == 2L) it() })
                val draft = cache.import(2)
                draft.start("scpl:b")
                b.setQuery("own", immediately = true)
                b.submit()
                advanceUntilIdle()
                assertEquals(1, draft.importer.progress.value.summary.matched)
                assertTrue(draft.importer.save(store, "B") != null)
                assertEquals("B", store.playlists.value.single().name)
                val snapshot = catalog.readBytes()
                val order = if (searchFirst) listOf(pendingSearch, pendingImport) else listOf(pendingImport, pendingSearch)
                for (response in order) {
                    response.complete(Unit)
                    advanceUntilIdle()
                    a.openResult(a.state.value) { history.record(FakeImportBackend.soundCloud(1)) }
                    assertNull(oldDraft.importer.save(store, "A"))
                    assertTrue(a.state.value.tracks.isEmpty())
                    assertEquals("own", b.state.value.tracks.single().title)
                    assertEquals(listOf("own"), recent.history)
                    assertTrue(snapshot.contentEquals(catalog.readBytes()))
                }
                val restored = PlaylistStore(catalog, writer = direct)
                assertEquals("B", restored.playlists.value.single().name)
                assertEquals(before, PlayHistory(log, writer = direct).taste(emptyList()))
                assertEquals(listOf("own"), SearchController(searchScope, FakeBackend(), recent, status).state.value.history)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun oldResponseCardAndHistoryCannotCrossSessionsOrReappearAfterRestart() = runTest {
        val scope = TestScope(testScheduler)
        val status = MutableStateFlow(both)
        val accounts = mutableMapOf<String, MemoryStore>()
        var generation = 0L
        fun open(user: String?, backend: FakeBackend): SearchController {
            val owner = ++generation
            val store = accounts.getOrPut(SearchHistory.scope(user)) { MemoryStore() }
            return SearchController(scope, backend, store, status, withOwner = { edit -> if (generation == owner) edit() })
        }
        val backend = FakeBackend()
        val previous = open("a", backend)
        previous.setQuery("heard", immediately = true)
        scope.advanceUntilIdle()
        val card = previous.state.value
        var played = 0
        previous.openResult(card) { played++ }
        assertEquals(1, played)

        val delayed = CompletableDeferred<Unit>()
        backend.gate = delayed
        previous.setQuery("pending", immediately = true)
        scope.runCurrent()
        val next = open("b", FakeBackend())
        next.setQuery("own", immediately = true)
        next.submit()
        scope.advanceUntilIdle()
        previous.openResult(card) { played++ }
        previous.submit()
        previous.remember("late")
        previous.cycleService()
        delayed.complete(Unit)
        scope.advanceUntilIdle()
        assertEquals(1, played)
        assertTrue(previous.state.value.tracks.isEmpty())
        assertTrue(previous.state.value.more.artists.isEmpty())
        assertEquals("own", next.state.value.tracks.single().title)
        assertEquals(listOf("own"), open("b", FakeBackend()).state.value.history)
        assertTrue(open(null, FakeBackend()).state.value.history.isEmpty())
        val returned = open("a", FakeBackend())
        previous.remember("old callback after sign-in")
        assertEquals(listOf("heard"), returned.state.value.history)
        assertEquals(listOf("heard"), accounts.getValue(SearchHistory.scope("a")).history)
        assertNull(accounts.getValue(SearchHistory.scope("a")).source)
    }

    @Test
    fun oldCardCannotStartPlaybackAfterTheAccountChangedBeforeRecomposition() = runTest {
        var active = true
        val scope = TestScope(testScheduler)
        val store = MemoryStore()
        val controller = SearchController(scope, FakeBackend(), store, MutableStateFlow(sc), withOwner = { if (active) it() })
        controller.setQuery("shown", immediately = true)
        scope.advanceUntilIdle()
        val card = controller.state.value
        assertEquals(SearchBody.Results, card.body)
        active = false
        controller.openResult(card) { error("stale action") }
        assertTrue(store.history.isEmpty())
    }

    @Test
    fun `typing waits for the pause and searches once`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend()
        val search = controller(scope, backend)

        search.setQuery("r")
        search.setQuery("ra")
        search.setQuery("rad")
        scope.advanceTimeBy(SearchController.DEBOUNCE_MS - 1)
        assertTrue(backend.calls.isEmpty())
        scope.advanceUntilIdle()

        assertEquals(listOf("tracks:rad:Soundcloud", "more:rad:Soundcloud"), backend.calls.sorted().reversed())
        assertEquals(1, search.state.value.tracks.size)
        assertEquals(SearchBody.Results, search.state.value.body)
    }

    @Test
    fun `immediate query skips the pause`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend()
        val search = controller(scope, backend)

        search.setQuery("radiohead", immediately = true)
        scope.runCurrent()

        assertTrue(backend.calls.isNotEmpty())
        assertEquals("radiohead", search.state.value.tracks.single().title)
    }

    @Test
    fun `new query cancels the previous one`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend()
        val search = controller(scope, backend)

        search.setQuery("first", immediately = true)
        search.setQuery("second", immediately = true)
        scope.advanceUntilIdle()

        assertEquals("second", search.state.value.tracks.single().title)
    }

    @Test
    fun `clearing the query empties results without a request`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend()
        val search = controller(scope, backend)
        search.setQuery("abc", immediately = true)
        scope.advanceUntilIdle()
        backend.calls.clear()

        search.setQuery("")
        scope.advanceUntilIdle()

        assertTrue(backend.calls.isEmpty())
        assertEquals(SearchBody.Idle, search.state.value.body)
        assertTrue(search.state.value.tracks.isEmpty())
    }

    @Test
    fun `failure becomes a message and keeps the app alive`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend().apply { failure = RuntimeException("ломается") }
        val search = controller(scope, backend)

        search.setQuery("abc", immediately = true)
        scope.advanceUntilIdle()

        val body = assertIs<SearchBody.Failed>(search.state.value.body)
        assertTrue(body.message.isNotBlank())
        assertEquals(false, search.state.value.loading)
    }

    @Test
    fun `a new query clears the error of the previous one while it loads`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend().apply { failure = RuntimeException("ломается") }
        val search = controller(scope, backend)
        search.setQuery("abc", immediately = true)
        scope.advanceUntilIdle()
        assertIs<SearchBody.Failed>(search.state.value.body)

        backend.failure = null
        backend.gate = CompletableDeferred()
        search.setQuery("abcd", immediately = true)
        scope.runCurrent()

        assertNull(search.state.value.error)
        assertEquals(true, search.state.value.loading)
        assertIs<SearchBody.Loading>(search.state.value.body)
    }

    @Test
    fun `repeated tracks artists and albums in the answer are shown once`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend().apply { duplicates = true }
        val search = controller(scope, backend)

        search.setQuery("abc", immediately = true)
        scope.advanceUntilIdle()

        assertEquals(1, search.state.value.tracks.size)
        assertEquals(1, search.state.value.more.artists.size)
        assertEquals(1, search.state.value.more.albums.size)
    }

    @Test
    fun `extra shelves failing does not fail the tracks`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend().apply { moreFailure = RuntimeException("нет") }
        val search = controller(scope, backend)

        search.setQuery("abc", immediately = true)
        scope.advanceUntilIdle()

        assertEquals(SearchBody.Results, search.state.value.body)
        assertTrue(search.state.value.more.artists.isEmpty())
    }

    @Test
    fun `tracks only kind does not ask for extra shelves`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend()
        val search = controller(scope, backend)
        search.setKind(SearchKind.Tracks)

        search.setQuery("abc", immediately = true)
        scope.advanceUntilIdle()

        assertTrue(backend.calls.none { it.startsWith("more:") })
    }

    @Test
    fun `cycling the service searches again and remembers the choice`() = runTest {
        val scope = TestScope(testScheduler)
        val backend = FakeBackend()
        val store = MemoryStore()
        val search = controller(scope, backend, store, MutableStateFlow(both))
        search.setQuery("abc", immediately = true)
        scope.advanceUntilIdle()
        backend.calls.clear()

        search.cycleService()
        scope.advanceUntilIdle()

        assertEquals(Service.Yandex, search.state.value.service)
        assertEquals(Service.Yandex, store.source)
        assertTrue(backend.calls.any { it == "tracks:abc:Yandex" })
    }

    @Test
    fun `disconnecting the chosen service switches to the one left`() = runTest {
        val scope = TestScope(testScheduler)
        val status = MutableStateFlow(both)
        val search = controller(scope, store = MemoryStore(source = Service.Yandex), status = status)
        scope.runCurrent()
        assertEquals(Service.Yandex, search.state.value.service)

        status.value = sc
        scope.runCurrent()

        assertEquals(Service.Soundcloud, search.state.value.service)
        assertEquals(listOf(Service.Soundcloud), search.state.value.available)
    }

    @Test
    fun `history is saved on submit and survives a new controller`() = runTest {
        val scope = TestScope(testScheduler)
        val store = MemoryStore()
        val search = controller(scope, store = store)

        search.setQuery("radiohead", immediately = true)
        search.submit()
        scope.advanceUntilIdle()
        search.forget("radiohead")

        assertEquals(emptyList(), store.history)
        search.remember("oasis")
        assertEquals(listOf("oasis"), controller(scope, store = store).state.value.history)
        search.clearHistory()
        assertEquals(emptyList(), store.history)
    }

    @Test
    fun `suggestion comes from history`() = runTest {
        val scope = TestScope(testScheduler)
        val search = controller(scope, store = MemoryStore(history = listOf("Radiohead")))

        assertEquals("Radiohead", search.suggestion("radio")?.full)
        assertNull(search.suggestion("zzz"))
    }

    @Test
    fun correctionStaysLocalUntilTappedAndAStaleChipDoesNothing() = runTest {
        val backend = FakeBackend()
        val search = controller(TestScope(testScheduler), backend, MemoryStore(listOf("Аврора")))
        search.setQuery("авроар")
        val chip = checkNotNull(search.suggestion("авроар"))
        advanceUntilIdle()
        assertEquals(listOf("tracks:авроар:Soundcloud", "more:авроар:Soundcloud"), backend.calls)
        assertEquals("авроар", search.state.value.query)
        search.setQuery("Зима")
        search.accept(chip)
        assertEquals("Зима", search.state.value.query)
        search.setQuery("авроар")
        search.accept(chip)
        runCurrent()
        assertEquals("Аврора", search.state.value.query)
        assertEquals(listOf("tracks:Аврора:Soundcloud", "more:Аврора:Soundcloud"), backend.calls.drop(2))
    }

    @Test
    fun exactTitleWinsBeforeDedupAndUnmatchedProviderResultsKeepTheirOrder() = runTest {
        val backend = FakeBackend().apply {
            response = listOf(
                Track("1", "Океан (live)", "Х"), Track("2", "Зима", "Х"), Track("3", "Снег", "Океан"),
                Track("4", "Север", "Х"), Track("1", "Океан", "Х"),
            )
        }
        val search = controller(TestScope(testScheduler), backend)
        search.setQuery("Океан", immediately = true)
        advanceUntilIdle()
        assertEquals(listOf("Океан", "Снег", "Зима", "Север"), search.state.value.tracks.map { it.title })
    }

    @Test
    fun offlineQueryNeverReachesTheProviderOnReconnectOrServiceChange() = runTest {
        val backend = FakeBackend()
        val status = MutableStateFlow(both)
        val offline = MutableStateFlow(true)
        val queries = mutableListOf<String>()
        val search = SearchController(
            backgroundScope, backend, MemoryStore(listOf("Аврора")), status, offline = offline,
            local = { text -> queries.add(text); listOf(Track("1", "Аврора", "Х")) },
        )
        search.setQuery("авроар", immediately = true)
        runCurrent()
        val shown = search.state.value
        assertEquals(SearchBody.Results, shown.body)
        assertEquals(SearchKind.Tracks, shown.kind)
        assertNull(search.suggestion("авроар"))
        search.cycleService()
        search.setKind(SearchKind.Artists)
        status.value = MusicCore.Status(yandex = ServiceAccount("b"))
        runCurrent()
        assertEquals(listOf("авроар"), queries)
        offline.value = false
        search.openResult(shown) { error("stale local card") }
        runCurrent()
        assertEquals(SearchBody.Idle, search.state.value.body)
        assertTrue(backend.calls.isEmpty())
        search.setQuery("Новый", immediately = true)
        runCurrent()
        assertEquals(listOf("tracks:Новый:Yandex", "more:Новый:Yandex"), backend.calls)
    }

    @Test
    fun offlineSwitchCancelsPendingProviderAndLateLocalResultCannotOverwriteTheLatestOne() = runTest {
        val backend = FakeBackend()
        val delayed = CompletableDeferred<Unit>()
        val offline = MutableStateFlow(false)
        val search = SearchController(
            backgroundScope, backend, MemoryStore(), MutableStateFlow(sc), offline = offline,
            local = { text ->
                if (text == "Старый") withContext(NonCancellable) { delayed.await() }
                listOf(Track("1", text, "Х"))
            },
        )
        search.setQuery("Старый")
        runCurrent()
        offline.value = true
        runCurrent()
        search.setQuery("Новый", immediately = true)
        runCurrent()
        delayed.complete(Unit)
        runCurrent()
        assertEquals("Новый", search.state.value.tracks.single().title)
        assertTrue(backend.calls.isEmpty())
    }

    @Test
    fun lateLocalAnswerCannotBePublishedAfterOwnerChangedAndReturned() = runTest {
        val offline = MutableStateFlow(true)
        val delayed = CompletableDeferred<Unit>()
        var generation = 1L
        val search = SearchController(
            backgroundScope, FakeBackend(), MemoryStore(listOf("Север")), MutableStateFlow(sc), offline = offline,
            local = { text -> delayed.await(); listOf(Track("1", text, "Х")) },
            withOwner = { if (generation == 1L) it() },
        )
        search.setQuery("Старый", immediately = true)
        runCurrent()
        generation += 2
        delayed.complete(Unit)
        runCurrent()
        assertTrue(search.state.value.tracks.isEmpty())
        offline.value = false
        runCurrent()
        assertNull(search.suggestion("Сев"))
    }

    @Test
    fun exactArtistAndAlbumBeatVariantsOfTheSameRef() = runTest {
        val backend = FakeBackend().apply {
            moreResponse = SearchResults(
                artists = listOf(Artist("1", "Север feat. X"), Artist("2", "Север live"), Artist("1", "Север")),
                albums = listOf(Album("3", "Север (Live)", "А"), Album("4", "Апрель", "Север"), Album("3", "Север", "А")),
            )
        }
        val search = controller(TestScope(testScheduler), backend)
        search.setQuery("Север", immediately = true)
        runCurrent()
        assertEquals(listOf("Север", "Север live"), search.state.value.more.artists.map { it.name })
        assertEquals(listOf("Север", "Апрель"), search.state.value.more.albums.map { it.title })
    }

    @Test
    fun cancellationByActiveProviderOrLocalDiskDoesNotKeepTheSpinner() = runTest {
        for (which in listOf("tracks", "more", "local")) {
            val backend = FakeBackend().apply {
                if (which == "tracks") failure = CancellationException("session changed")
                if (which == "more") moreFailure = CancellationException("session changed")
            }
            val search = SearchController(
                backgroundScope, backend, MemoryStore(), MutableStateFlow(sc),
                offline = MutableStateFlow(which == "local"),
                local = { throw CancellationException("session changed") },
            )
            search.setQuery("Север", immediately = true)
            runCurrent()
            assertEquals(SearchBody.Empty, search.state.value.body, which)
        }
    }
}
