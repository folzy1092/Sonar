package com.folzy.sonar.core.importer

import com.folzy.sonar.core.importer.FakeImportBackend.Companion.soundCloud
import com.folzy.sonar.core.importer.FakeImportBackend.Companion.spotify
import com.folzy.sonar.core.importer.FakeImportBackend.Companion.yandex
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.providers.CatalogLink
import com.folzy.sonar.core.providers.LinkItem
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistCopySize
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Те же случаи, что `ios/SonarTests/PlaylistImportTests.swift`, плюс перенос в свой плейлист (обновление по `source_ref`). */
class PlaylistImportTest {
    private lateinit var dir: File
    private var clock = 1_000L

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("playlist-import").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun store() = PlaylistStore(File(dir, "collections.json"), now = { clock++ }, writer = Executor { it.run() })

    private val ymPlaylist = "ympl:7:1000"

    // region Что за ссылка

    @Test
    fun readyRefsOfPlaylistsAndAlbumsAreCollections() {
        assertEquals(PlaylistImport.Target.Collection("scpl:5"), PlaylistImport.target("  scpl:5 "))
        assertEquals(PlaylistImport.Target.Collection("ymalb:9"), PlaylistImport.target("ymalb:9"))
        assertEquals(
            PlaylistImport.Target.Collection("ympl:folzy:1000"),
            PlaylistImport.target("https://music.yandex.ru/users/folzy/playlists/1000"),
        )
    }

    @Test
    fun soundCloudLinkNeedsTheApiToTellPlaylistFromAlbum() {
        val url = "https://soundcloud.com/folzy/sets/road"
        assertEquals(PlaylistImport.Target.SoundCloud(url), PlaylistImport.target(url))
    }

    @Test
    fun appleTrackArtistAndGarbageAreNotCollections() {
        val apple = "https://music.apple.com/ru/playlist/x/pl.123"
        assertEquals(PlaylistImport.Target.Catalog(CatalogLink.parse(apple)!!), PlaylistImport.target(apple))
        // ссылка на трек или исполнителя — ссылка, но не на плейлист
        assertEquals(PlaylistImport.Target.NotCollection, PlaylistImport.target("https://music.yandex.ru/album/1/track/5"))
        assertEquals(PlaylistImport.Target.NotCollection, PlaylistImport.target("https://music.yandex.ru/artist/5"))
        // голый ref трека — не ссылка (как на iPhone)
        assertEquals(PlaylistImport.Target.NotLink, PlaylistImport.target("ym:5"))
        assertEquals(PlaylistImport.Target.NotLink, PlaylistImport.target("просто текст"))
        assertEquals(PlaylistImport.Target.NotLink, PlaylistImport.target(""))
    }

    // endregion

    // region Чтение источника

    @Test
    fun playlistSourceHasHeadFromTheServiceAndTracksInOrder() = runBlocking {
        val backend = FakeImportBackend(playlists = mapOf(ymPlaylist to listOf(yandex(1), yandex(2))))

        val source = PlaylistImport.source(ymPlaylist, backend)

        assertEquals(ImportHead(ServiceID.Ym, false, "Дорога", "Ян", "https://c/p.jpg", 2, ymPlaylist), source.head)
        assertEquals(listOf("ym:1", "ym:2"), source.tracks.map { it.ref })
    }

    @Test
    fun albumSourceIsMarkedAsAlbumAndOwnedByItsArtist() = runBlocking {
        val backend = FakeImportBackend(albums = mapOf("ymalb:9" to listOf(yandex(1))))

        val head = PlaylistImport.source("ymalb:9", backend).head

        assertEquals(ImportHead(ServiceID.Ym, true, "Альбом", "Артист", "https://c/a.jpg", 1, "ymalb:9"), head)
    }

    @Test
    fun soundCloudLinkIsResolvedThenReadAsPlaylistOrAlbum() = runBlocking {
        val url = "https://soundcloud.com/folzy/sets/road"
        val asPlaylist = FakeImportBackend(
            resolved = LinkItem.FoundPlaylist(ServicePlaylist("scpl:5", "Дорога", "Ян")),
            playlists = mapOf("scpl:5" to listOf(soundCloud(1))),
        )
        assertEquals("scpl:5", PlaylistImport.source(url, asPlaylist).head.source)

        val asAlbum = FakeImportBackend(
            resolved = LinkItem.FoundAlbum(Album("scalb:6", "Альбом", "Артист")),
            albums = mapOf("scalb:6" to listOf(soundCloud(1))),
        )
        val head = PlaylistImport.source(url, asAlbum).head
        assertTrue(head.album)
        assertEquals("scalb:6", head.source)
    }

    @Test
    fun refusalsAreServiceErrorsWithTranslatableText() = runBlocking {
        val backend = FakeImportBackend()
        fun failure(raw: String) = runBlocking { assertFailsWith<ServiceError> { PlaylistImport.source(raw, backend) }.message }
        assertEquals(PlaylistImport.NOT_A_LINK, failure("привет"))
        assertEquals(PlaylistImport.ONLY_COLLECTIONS, failure("https://music.yandex.ru/album/1/track/5"))
        assertEquals(PlaylistImport.NOT_A_LINK, failure("ym:5"))
        assertEquals(CATALOG_UNAVAILABLE, failure("https://music.apple.com/ru/playlist/x/pl.123"))
        val track = FakeImportBackend(resolved = LinkItem.FoundTrack(soundCloud(1)))
        assertEquals(
            PlaylistImport.ONLY_COLLECTIONS,
            assertFailsWith<ServiceError> { PlaylistImport.source("https://soundcloud.com/a/b", track) }.message,
        )
    }

    // endregion

    // region Прогресс

    @Test
    fun eventsGoHeadThenOneStepPerTrackThenFinished() = runBlocking {
        val twin = yandex(9, artist = "Artist1", title = "Song1")
        val backend = FakeImportBackend(
            playlists = mapOf("sppl:x" to listOf(spotify(1), soundCloud(2), spotify(3))),
            onSearch = { _, service -> if (service == ServiceID.Ym) listOf(twin) else emptyList() },
        )

        val events = PlaylistImport.events("sppl:x", backend).toList()

        assertIs<ImportEvent.Head>(events.first())
        assertEquals(ImportEvent.Finished, events.last())
        val steps = events.filterIsInstance<ImportEvent.Step>().map { it.step }.sortedBy { it.index }
        assertEquals(listOf(ImportStatus.Found, ImportStatus.Kept, ImportStatus.Missing), steps.map { it.status })
        assertEquals(5, events.size)
    }

    @Test
    fun unreadableSourceEndsWithFailedNotAnException() = runBlocking {
        val events = PlaylistImport.events("ymalb:404", FakeImportBackend()).toList()

        assertEquals(listOf<ImportEvent>(ImportEvent.Failed("Неизвестный альбом ymalb:404")), events)
    }

    @Test
    fun searchRunsNoMoreThanParallelAtOnce() = runBlocking {
        val backend = FakeImportBackend(
            playlists = mapOf("sppl:x" to (1..12).map { spotify(it) }),
            onSearch = { _, _ ->
                delay(15)
                emptyList()
            },
        )

        val events = PlaylistImport.events("sppl:x", backend, parallel = 3).toList()

        assertEquals(12, events.count { it is ImportEvent.Step })
        assertTrue(backend.maxActive in 2..3, "одновременно искалось ${backend.maxActive}")
    }

    @Test
    fun stoppedCollectorStopsSearching() = runBlocking {
        val backend = FakeImportBackend(
            playlists = mapOf("sppl:x" to (1..50).map { spotify(it) }),
            onSearch = { _, _ ->
                delay(20)
                emptyList()
            },
        )
        val seen = mutableListOf<ImportEvent>()
        val job = launch(Dispatchers.Default) { PlaylistImport.events("sppl:x", backend, parallel = 2).collect { seen += it } }
        delay(100)
        job.cancelAndJoin()
        val asked = backend.queries.size

        delay(100)

        assertEquals(asked, backend.queries.size)
        assertTrue(asked < 100, "искалось $asked запросов")
    }

    // endregion

    // region Состояние и сводка

    private val head = ImportHead(ServiceID.Sp, false, "Дорога", "Ян", null, 3, "sppl:x")

    private fun stateWith(vararg steps: ImportStep): ImportState {
        val tracks = listOf(spotify(1), spotify(2), spotify(3))
        return steps.fold(ImportState().applying(ImportEvent.Head(head, tracks))) { state, step -> state.applying(ImportEvent.Step(step)) }
    }

    @Test
    fun headCreatesEmptySlotsAndStepsFillThemByIndex() {
        val empty = stateWith()
        assertEquals(listOf(null, null, null), empty.steps)

        val one = stateWith(ImportStep(2, ImportStatus.Missing, null))

        assertEquals(listOf(null, null, ImportStep(2, ImportStatus.Missing, null)), one.steps)
        // исходное состояние не менялось
        assertEquals(listOf(null, null, null), empty.steps)
    }

    @Test
    fun stepOutOfRangeAndTerminalEventsChangeNothing() {
        val state = stateWith()

        assertEquals(state, state.applying(ImportEvent.Step(ImportStep(9, ImportStatus.Kept, null))))
        assertEquals(state, state.applying(ImportEvent.Finished))
        assertEquals(state, state.applying(ImportEvent.Failed("x")))
    }

    @Test
    fun summaryCountsCheckedMatchedAndMissing() {
        val partial = stateWith(ImportStep(0, ImportStatus.Found, yandex(9)), ImportStep(2, ImportStatus.Missing, null))
        val summary = PlaylistImport.summary(partial)

        assertEquals(ImportSummary(checked = 2, matched = 1, total = 3, missing = listOf(2), done = false), summary)
        assertEquals(2.0 / 3, PlaylistImport.progressShare(summary))

        val full = stateWith(
            ImportStep(0, ImportStatus.Found, yandex(9)), ImportStep(1, ImportStatus.Kept, soundCloud(1)),
            ImportStep(2, ImportStatus.Missing, null),
        )
        assertTrue(PlaylistImport.summary(full).done)
        assertEquals(1.0, PlaylistImport.progressShare(PlaylistImport.summary(full)))
        assertEquals(0.0, PlaylistImport.progressShare(PlaylistImport.summary(ImportState.Empty)))
    }

    @Test
    fun reviewedRepeatsSurviveSaveWithoutDuplicatingUnrelatedMatches() {
        val src = listOf(spotify(1), spotify(2), spotify(1), spotify(3))
        var state = ImportState().applying(ImportEvent.Head(head, src))
        for (i in listOf(3, 0, 1, 2)) {
            val step = ImportStep(i, ImportStatus.Found, if (i == 1) yandex(2) else yandex(1))
            state = state.applying(ImportEvent.Step(step))
        }
        assertEquals(2, state.rows().tracks.size)
        val selected = state.rows(keepRepeats = true)
        assertEquals(setOf(3), selected.ambiguous)
        assertEquals(listOf("ym:1", "ym:2", "ym:1"), selected.tracks.map { it.ref })
        val store = store()
        val saved = PlaylistImport.save(store, "scpl:1", "Set", selected.tracks, keepRepeats = true)!!
        assertEquals(selected.tracks, store.playlist(saved.id)!!.tracks)
        assertEquals(selected.tracks, store().playlist(saved.id)!!.tracks)
    }

    @Test
    fun importTracksKeepSourceOrderWithoutRepeatsAndMissing() {
        val twin = yandex(9)
        val state = stateWith(
            ImportStep(2, ImportStatus.Found, twin), ImportStep(0, ImportStatus.Found, twin), ImportStep(1, ImportStatus.Missing, null),
        )

        assertEquals(listOf("ym:9"), PlaylistImport.importTracks(state).map { it.ref })

        val both = stateWith(
            ImportStep(0, ImportStatus.Kept, soundCloud(1)), ImportStep(1, ImportStatus.Found, twin),
            ImportStep(2, ImportStatus.Kept, soundCloud(2)),
        )
        assertEquals(listOf("sc:1", "ym:9", "sc:2"), PlaylistImport.importTracks(both).map { it.ref })
    }

    @Test
    fun pairIsShownOnlyForFoundAndDifferentTrack() {
        val source = spotify(1)
        val twin = yandex(9)

        assertEquals(twin, PlaylistImport.pair(ImportStep(0, ImportStatus.Found, twin), source))
        assertNull(PlaylistImport.pair(ImportStep(0, ImportStatus.Kept, source), source))
        assertNull(PlaylistImport.pair(ImportStep(0, ImportStatus.Found, source), source))
        assertNull(PlaylistImport.pair(null, source))
    }

    @Test
    fun manualQueryCollapsesWhitespace() {
        assertEquals("Артист Название трека", PlaylistImport.manualQuery(spotify(1, artist = "  Артист ", title = "Название \n трека")))
    }

    @Test
    fun unreadCountIsHowManyTracksTheSourceDidNotGive() {
        val state = ImportState(head = head.copy(total = 5), tracks = listOf(spotify(1), spotify(2)))
        assertEquals(3, PlaylistImport.unreadCount(state))
        assertEquals(0, PlaylistImport.unreadCount(ImportState.Empty))
    }

    // endregion

    // region Сохранение в свой плейлист

    @Test
    fun firstSaveCreatesPlaylistWithSourceRefAndSourceTitle() {
        val store = store()

        val saved = PlaylistImport.save(store, "scpl:5", "Дорога", listOf(soundCloud(1), soundCloud(2)))

        val created = assertIs<ImportSaved.Created>(saved)
        val playlist = store.playlist(created.id)!!
        assertEquals("Дорога", playlist.name)
        assertEquals("scpl:5", playlist.sourceRef)
        assertEquals(listOf("sc:1", "sc:2"), playlist.tracks.map { it.ref })
    }

    @Test
    fun typedNameWinsAndEmptyNamesFallBackToWordPlaylist() {
        val store = store()

        val named = PlaylistImport.save(store, "scpl:1", "Дорога", listOf(soundCloud(1)), name = "  Моё ")
        val unnamed = PlaylistImport.save(store, "scpl:2", "  ", listOf(soundCloud(1)))

        assertEquals("Моё", store.playlist(named!!.id)!!.name)
        assertEquals("Плейлист", store.playlist(unnamed!!.id)!!.name)
    }

    @Test
    fun nothingToSaveGivesNullAndNoPlaylist() {
        val store = store()

        assertNull(PlaylistImport.save(store, "scpl:5", "Дорога", emptyList()))
        assertTrue(store.playlists.value.isEmpty())
    }

    @Test
    fun secondSaveOfTheSameSourceMakesANewPlaylistAndLeavesTheFirstAlone() {
        val store = store()
        val first = PlaylistImport.save(store, "scpl:5", "Дорога", listOf(soundCloud(1), soundCloud(2)))!!
        val stamp = store.playlist(first.id)!!.updatedAt

        val again = PlaylistImport.save(store, "scpl:5", "Дорога", listOf(soundCloud(1), soundCloud(2), soundCloud(3)))

        val second = assertIs<ImportSaved.Created>(again)
        assertNotEquals(first.id, second.id)
        assertEquals(2, store.playlists.value.size)
        assertEquals(listOf("sc:1", "sc:2"), store.playlist(first.id)!!.tracks.map { it.ref })
        assertEquals(stamp, store.playlist(first.id)!!.updatedAt)
        assertEquals(listOf("sc:1", "sc:2", "sc:3"), store.playlist(second.id)!!.tracks.map { it.ref })
        assertEquals("scpl:5", store.playlist(second.id)!!.sourceRef)
    }

    @Test
    fun differentSourcesMakeDifferentPlaylists() {
        val store = store()

        val a = PlaylistImport.save(store, "scpl:1", "А", listOf(soundCloud(1)))!!
        val b = PlaylistImport.save(store, "ympl:7:1000", "Б", listOf(yandex(1)))!!

        assertNotEquals(a.id, b.id)
        assertEquals(2, store.playlists.value.size)
    }

    @Test
    fun transferTakesTracksAsIsWithoutSearch() = runBlocking {
        val store = store()
        val backend = FakeImportBackend(playlists = mapOf(ymPlaylist to listOf(yandex(1), soundCloud(2))))

        val saved = PlaylistImport.transfer(ServicePlaylist(ymPlaylist, "Дорога", "Ян"), backend, store) { it() }

        assertIs<ImportSaved.Created>(saved)
        assertEquals(listOf("ym:1", "sc:2"), store.playlist(saved.id)!!.tracks.map { it.ref })
        assertEquals(ymPlaylist, store.playlist(saved.id)!!.sourceRef)
        assertTrue(backend.queries.isEmpty())
    }

    @Test
    fun operationCapAndDestinationCapacityAreIndependent() {
        val size = PlaylistCopySize(total = 2200, limited = true, batch = 2000)
        assertEquals(2200, size.total)
        assertEquals(500, size.count)
        assertTrue(size.needsConfirmation)
        assertEquals(2000, size.copy(limited = false).count)
        assertEquals(350, size.copy(batch = 350).count)
        assertFalse(PlaylistCopySize(500, true).needsConfirmation)
    }

    @Test
    fun transferPreservesFullSourceAndNeedsApprovalForTheActualDeduplicatedSize() = runBlocking {
        val store = store()
        store.limited = { true }
        val songs = (1..501).map { yandex(it) }
        val source = listOf(songs.first()) + songs
        val backend = FakeImportBackend(playlists = mapOf(ymPlaylist to source))
        val list = ServicePlaylist(ymPlaylist, "Дорога", "Ян")
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            PlaylistImport.transfer(list, backend, store, { _, _ -> false }) { it() }
        }
        assertTrue(store.playlists.value.isEmpty())
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            PlaylistImport.transfer(list, backend, store, { _, _ -> store.limited = { false }; true }) { it() }
        }
        assertTrue(store.playlists.value.isEmpty())
        store.limited = { true }
        val kept = PlaylistImport.transfer(list, backend, store, { count, total ->
            assertEquals(500, count)
            assertEquals(501, total)
            true
        }) { it() }
        assertEquals(songs.take(500), store.playlist(kept.id)!!.tracks)
        assertEquals(502, source.size)
        store.limited = { false }
        val all = PlaylistImport.transfer(list, backend, store) { it() }
        assertEquals(songs, store.playlist(all.id)!!.tracks)
    }

    @Test
    fun transferOfEmptyPlaylistIsAnError() = runBlocking {
        val store = store()
        val backend = FakeImportBackend(playlists = mapOf(ymPlaylist to emptyList()))

        val error = assertFailsWith<ServiceError> {
            PlaylistImport.transfer(ServicePlaylist(ymPlaylist, "Дорога", "Ян"), backend, store) { it() }
        }

        assertEquals("Плейлист пуст", error.message)
        assertTrue(store.playlists.value.isEmpty())
    }

    @Test
    fun transferTwiceMakesTwoPlaylists() = runBlocking {
        val store = store()
        val list = ServicePlaylist(ymPlaylist, "Дорога", "Ян")
        val first = PlaylistImport.transfer(list, FakeImportBackend(playlists = mapOf(ymPlaylist to listOf(yandex(1)))), store) { it() }

        val second = PlaylistImport.transfer(list, FakeImportBackend(playlists = mapOf(ymPlaylist to listOf(yandex(1), yandex(2)))), store) { it() }

        assertNotEquals(first.id, second.id)
        assertEquals(2, store.playlists.value.size)
        assertEquals(listOf("ym:1"), store.playlist(first.id)!!.tracks.map { it.ref })
        assertEquals(listOf("ym:1", "ym:2"), store.playlist(second.id)!!.tracks.map { it.ref })
    }

    // endregion

    // region PlaylistImporter (StateFlow для экрана)

    private suspend fun PlaylistImporter.untilDone() = withTimeout(5_000) { progress.first { !it.running && it.state.head != null || it.error != null } }

    @Test
    fun importerPublishesProgressAndSavesOnceFoundTracks() = runBlocking {
        val twin = yandex(9, artist = "Artist1", title = "Song1")
        val backend = FakeImportBackend(
            playlists = mapOf("sppl:x" to listOf(spotify(1), spotify(2))),
            onSearch = { _, service -> if (service == ServiceID.Ym) listOf(twin) else emptyList() },
        )
        val importer = PlaylistImporter(backend, CoroutineScope(Dispatchers.Default))
        val store = store()

        importer.start("sppl:x")
        val done = importer.untilDone()

        assertTrue(done.summary.done)
        assertEquals(ImportSummary(checked = 2, matched = 1, total = 2, missing = listOf(1), done = true), done.summary)
        val saved = assertIs<ImportSaved.Created>(importer.save(store, name = "Перенос"))
        assertEquals(listOf("ym:9"), store.playlist(saved.id)!!.tracks.map { it.ref })
        // повторный вызов того же переноса — тот же результат, а не второй плейлист
        assertEquals(saved, importer.save(store))
        assertEquals(1, store.playlists.value.size)
    }

    @Test
    fun manualChoicesFollowOccurrencesWithoutRewritingTheAutomaticMatch() = runBlocking {
        val source = spotify(1)
        val automatic = yandex(1)
        val alternate = yandex(2, source.artist, "${source.title} (Clean)")
        val skipped = spotify(3)
        val backend = FakeImportBackend(
            playlists = mapOf("sppl:x" to listOf(source, source, skipped)),
            onSearch = { _, _ -> listOf(automatic, alternate, alternate, automatic.copy(available = false), skipped) },
        )
        val importer = PlaylistImporter(backend, this)
        importer.start("sppl:x")
        val done = importer.untilDone()
        assertEquals(listOf(2), done.summary.missing)
        val target = requireNotNull(importer.selection(1))
        assertEquals(listOf(automatic, alternate), importer.alternatives(target, "найти издание"))
        assertFalse(importer.choose(target, skipped))
        assertFalse(importer.choose(target, alternate.copy(available = false)))
        assertTrue(importer.choose(target, alternate))
        val amended = importer.progress.value.state
        assertEquals(done.state.steps, amended.steps)
        assertEquals(automatic, amended.selectedStep(0)?.track)
        assertEquals(alternate, amended.selectedStep(1)?.track)
        assertEquals(listOf(automatic, alternate), PlaylistImport.importTracks(amended))
        assertTrue(importer.choose(target, null))
        assertEquals(done, importer.progress.value)

        val missing = requireNotNull(importer.selection(2))
        assertTrue(importer.choose(missing, alternate))
        assertEquals(3, importer.progress.value.summary.matched)
        assertTrue(importer.progress.value.summary.missing.isEmpty())
        assertEquals(ImportStatus.Missing, importer.progress.value.state.steps[2]?.status)
        val store = store()
        val created = assertIs<ImportSaved.Created>(importer.save(store))
        assertEquals(listOf(automatic.ref, alternate.ref), store.playlist(created.id)!!.tracks.map { it.ref })
        assertFalse(importer.choose(missing, null))
        assertNull(importer.selection(2))
    }

    @Test
    fun aLateVersionSearchAndOldRowNeverReachAnotherLinkOrOwner() = runBlocking {
        val source = spotify(1)
        val result = yandex(10)
        var active = true
        val provider = FakeImportBackend(
            playlists = mapOf("sppl:x" to listOf(source), "sppl:y" to listOf(source)),
            onSearch = { query, _ ->
                if (query == "переключить") active = false
                listOf(result)
            },
        )
        val importer = PlaylistImporter(provider, this, isCurrent = { active })
        importer.start("sppl:x")
        importer.untilDone()
        val old = requireNotNull(importer.selection(0))
        assertTrue(importer.choose(old, result))
        importer.start("sppl:y")
        assertTrue(importer.untilDone().state.choices.isEmpty())
        assertFalse(importer.choose(old, result))
        assertTrue(importer.alternatives(old, "старый запрос").isEmpty())
        val current = requireNotNull(importer.selection(0))
        assertFailsWith<CancellationException> { importer.alternatives(current, "переключить") }
        assertFalse(importer.choose(current, result))
        assertTrue(importer.progress.value.state.choices.isEmpty())
        assertNull(importer.save(store()))
        assertEquals(1, provider.queries.count { it.second == "переключить" })
    }

    @Test
    fun importerOfSameSourceTwiceMakesASecondPlaylist() = runBlocking {
        val store = store()
        val scope = CoroutineScope(Dispatchers.Default)
        val first = PlaylistImporter(FakeImportBackend(playlists = mapOf("scpl:5" to listOf(soundCloud(1)))), scope)
        first.start("scpl:5")
        first.untilDone()
        val created = assertIs<ImportSaved.Created>(first.save(store))

        val second = PlaylistImporter(FakeImportBackend(playlists = mapOf("scpl:5" to listOf(soundCloud(1), soundCloud(2)))), scope)
        second.start("scpl:5")
        second.untilDone()
        val again = assertIs<ImportSaved.Created>(second.save(store))

        assertNotEquals(created.id, again.id)
        assertEquals(2, store.playlists.value.size)
        assertEquals(listOf("sc:1"), store.playlist(created.id)!!.tracks.map { it.ref })
    }

    @Test
    fun importerReportsReadErrorAndHasNothingToSave() = runBlocking {
        val importer = PlaylistImporter(FakeImportBackend(), CoroutineScope(Dispatchers.Default))

        importer.start("привет")
        val failed = importer.untilDone()

        assertEquals(PlaylistImport.NOT_A_LINK, failed.error)
        assertNull(importer.save(store()))
    }

    @Test
    fun importerCancelStopsAndKeepsWhatWasFound() = runBlocking {
        val backend = FakeImportBackend(
            playlists = mapOf("sppl:x" to (1..40).map { spotify(it) }),
            onSearch = { _, _ ->
                delay(20)
                emptyList()
            },
        )
        val importer = PlaylistImporter(backend, CoroutineScope(Dispatchers.Default), parallel = 2)

        importer.start("sppl:x")
        withTimeout(5_000) { importer.progress.first { it.summary.checked >= 2 } }
        importer.cancel()
        val stopped = importer.progress.value
        delay(100)

        assertEquals(false, stopped.running)
        assertEquals(stopped.summary.checked, importer.progress.value.summary.checked)
        assertTrue(importer.progress.value.summary.checked < 40)
    }

    @Test
    fun cancelBeforeTheHeadArrivesReturnsToIdle() = runBlocking {
        val importer = PlaylistImporter(neverReadingBackend(), CoroutineScope(Dispatchers.Default))

        importer.start("sppl:x")
        assertTrue(importer.progress.value.running)
        importer.cancel()

        assertEquals(ImportProgress(), importer.progress.value)
    }

    @Test
    fun cancelAfterTheHeadKeepsTheHeadAndStopsRunning() = runBlocking {
        val backend = FakeImportBackend(
            playlists = mapOf("sppl:x" to (1..10).map { spotify(it) }),
            onSearch = { _, _ -> awaitCancellation() },
        )
        val importer = PlaylistImporter(backend, CoroutineScope(Dispatchers.Default))

        importer.start("sppl:x")
        withTimeout(5_000) { importer.progress.first { it.state.head != null } }
        importer.cancel()

        assertEquals(false, importer.progress.value.running)
        assertTrue(importer.progress.value.state.head != null)
    }

    /** Источник, который не отвечает: шапка не придёт, пока не отменят. */
    private fun neverReadingBackend(): ImportBackend = object : ImportBackend by FakeImportBackend() {
        override suspend fun playlist(ref: String): PlaylistContents = awaitCancellation()
    }

    // endregion
}
