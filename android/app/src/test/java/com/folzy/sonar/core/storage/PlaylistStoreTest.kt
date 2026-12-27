package com.folzy.sonar.core.storage

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Те же случаи, что `ios/SonarTests/PlaylistStoreTests.swift`, плюс файл и degraded. */
class PlaylistStoreTest {
    private lateinit var dir: File
    private lateinit var file: File
    private var clock = 1_000L
    private val direct = Executor { it.run() }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("playlist-store").toFile()
        file = File(dir, "sub/collections.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun track(n: Int, duration: Int = 60_000, cover: String? = null) =
        Track(ref = "sc:$n", title = "T$n", artist = "A$n", durationMs = duration, coverUrl = cover)

    private fun store(): PlaylistStore = PlaylistStore(file, now = { clock++ }, writer = direct)

    @Test
    fun undoRemovesOnlyTheChosenImportAndNeverAnOrdinaryPlaylist() {
        val store = store()
        val source = "scpl:1"
        val songs = listOf(track(1), track(2))
        val a = assertNotNull(store.createImported("A", songs, source))
        val b = assertNotNull(store.createImported("B", songs, source))
        val c = assertNotNull(store.create("C", songs, source))
        assertNull(store.importUndo(c))
        val preview = assertNotNull(store.importUndo(a))
        assertTrue(preview.removesPlaylist)
        assertTrue(store.undoImport(preview))
        assertFalse(store.undoImport(preview))
        assertNull(store.playlist(a))
        assertEquals(songs, store.playlist(b)?.tracks)
        assertEquals(songs, store.playlist(c)?.tracks)
        assertNull(store().importUndo(a))
    }

    @Test
    fun undoPreservesOnlyEditedRepeatAndItsEntryIdAfterRestart() {
        val store = store()
        val songs = listOf(track(1), track(2), track(1))
        val id = assertNotNull(store.createImported("A", songs, "scpl:1", keepRepeats = true))
        val list = assertNotNull(store.playlist(id))
        val original = assertNotNull(store.syncEntryIds(list))
        val changed = track(1).copy(title = "Изменённый повтор")
        store.applySynced(listOf(list.copy(tracks = listOf(track(1), track(2), changed))))
        val restored = store()
        val plan = assertNotNull(restored.importUndo(id))
        assertEquals(listOf(changed), plan.conflicts)
        assertTrue(restored.undoImport(plan))
        val reopened = store()
        val result = assertNotNull(reopened.playlist(id))
        assertEquals(listOf(changed), result.tracks)
        assertEquals(listOf(original.last()), reopened.syncEntryIds(result))
    }

    @Test
    fun undoKeepsLaterManualInsertionsAndTheSameTrackReAddedAfterRemovalEvenAfterRestart() {
        val store = store()
        val id = assertNotNull(store.createImported("A", listOf(track(1), track(2), track(3)), "scpl:1"))
        store.add(listOf(track(4)), id, atStart = true)
        store.remove(setOf("sc:2"), id)
        store.add(listOf(track(2)), id, atStart = false)
        store.rename(id, "Моё")
        val restored = store()
        val preview = assertNotNull(restored.importUndo(id))
        assertEquals(listOf(track(2)), preview.conflicts)
        assertTrue(restored.undoImport(preview))
        val result = assertNotNull(store().playlist(id))
        assertEquals("Моё", result.name)
        assertEquals(listOf(track(4), track(2)), result.tracks)
        assertNull(result.sourceRef)
        assertNull(store().importUndo(id))
    }

    @Test
    fun undoRejectsAStaleDialogAndOtherProfilesAndPreservesChangedSongs() {
        val store = store()
        store.importProfile = { "first" }
        val id = assertNotNull(store.createImported("B", listOf(track(1), track(2), track(3), track(4)), "scpl:1"))
        val initial = assertNotNull(store.importUndo(id))
        store.importProfile = { "other" }
        assertNull(store.importUndo(id))
        assertFalse(store.undoImport(initial))
        store.importProfile = { "first" }
        val changed = track(2).copy(title = "Другая запись")
        val now = assertNotNull(store.playlist(id))
        store.applySynced(listOf(now.copy(tracks = listOf(track(3), changed, track(1), track(4)))))
        assertFalse(store.undoImport(initial))
        val latest = assertNotNull(store.importUndo(id))
        assertEquals(listOf(track(3), changed, track(1)), latest.conflicts)
        assertTrue(store.undoImport(latest))
        assertEquals(latest.conflicts, store.playlist(id)?.tracks)
    }

    // region PlaylistMath

    @Test
    fun cleanNameTrimsCutsAndRejectsEmpty() {
        assertNull(PlaylistMath.cleanName("  \n "))
        assertEquals("Дорога", PlaylistMath.cleanName("  Дорога \n"))
        assertEquals(100, PlaylistMath.cleanName("x".repeat(150))!!.length)
    }

    @Test
    fun cleanNameDoesNotSplitSurrogatePairs() {
        val name = PlaylistMath.cleanName("😀".repeat(150))!!
        assertEquals(100, name.codePointCount(0, name.length))
    }

    @Test
    fun addSkipsKnownAndDuplicatesAndRespectsPosition() {
        val list = listOf(track(1), track(2))
        val end = PlaylistMath.add(listOf(track(2), track(3), track(3), track(4)), list, atStart = false)
        assertEquals(listOf("sc:1", "sc:2", "sc:3", "sc:4"), end.list.map { it.ref })
        assertEquals(2, end.added)
        val start = PlaylistMath.add(listOf(track(3), track(4)), list, atStart = true)
        assertEquals(listOf("sc:3", "sc:4", "sc:1", "sc:2"), start.list.map { it.ref })
        val none = PlaylistMath.add(listOf(track(1)), list, atStart = true)
        assertEquals(0, none.added)
        assertEquals(list, none.list)
    }

    @Test
    fun reorderDropsMissingUnknownAndRepeats() {
        val list = listOf(track(1), track(2), track(3))
        assertEquals(
            listOf("sc:3", "sc:1"),
            PlaylistMath.reorder(list, listOf("sc:3", "sc:9", "sc:1", "sc:3")).map { it.ref },
        )
    }

    @Test
    fun reorderConsumesEachActualOccurrenceOnceWithItsOwnMetadata() {
        val list = listOf(track(1), track(2), track(1).copy(title = "Другой вариант"), track(3))
        val order = listOf("sc:2", "sc:1", "sc:1", "sc:1", "sc:9", "sc:2")
        assertEquals(listOf(list[1], list[0], list[2]), PlaylistMath.reorder(list, order))
    }

    @Test
    fun removingByPlaceKeepsOtherCopies() {
        val list = listOf(track(1), track(2), track(1), track(3))
        val result = PlaylistMath.removing(listOf(PlaylistSpot(2, track(1))), list)
        assertEquals(listOf("sc:1", "sc:2", "sc:3"), result.list.map { it.ref })
        assertEquals(listOf(2), result.removed.map { it.index })
    }

    @Test
    fun removingSkipsStaleAndRepeatedPlacesAndSorts() {
        val list = listOf(track(1), track(2), track(3))
        val result = PlaylistMath.removing(
            listOf(PlaylistSpot(2, track(3)), PlaylistSpot(0, track(1)), PlaylistSpot(1, track(9)), PlaylistSpot(0, track(1)), PlaylistSpot(7, track(1))),
            list,
        )
        assertEquals(listOf("sc:2"), result.list.map { it.ref })
        assertEquals(listOf(0, 2), result.removed.map { it.index })
        val nothing = PlaylistMath.removing(listOf(PlaylistSpot(1, track(9))), list)
        assertEquals(list, nothing.list)
        assertTrue(nothing.removed.isEmpty())
    }

    @Test
    fun restoringPutsBackExactOrderOrAppendsWhenShorter() {
        val list = listOf(track(1), track(2), track(1), track(3))
        val removal = PlaylistMath.removing(listOf(PlaylistSpot(0, track(1)), PlaylistSpot(3, track(3))), list)
        assertEquals(list, PlaylistMath.restoring(removal.removed, removal.list))
        assertEquals(listOf("sc:5", "sc:7"), PlaylistMath.restoring(listOf(PlaylistSpot(9, track(7))), listOf(track(5))).map { it.ref })
    }

    @Test
    fun freeNameFindsFirstFreeCaseInsensitive() {
        assertEquals("Новый", PlaylistMath.freeName("Новый", emptyList()))
        assertEquals("Новый 2", PlaylistMath.freeName("Новый", listOf("новый")))
        assertEquals("Новый 3", PlaylistMath.freeName("Новый", listOf("Новый", "НОВЫЙ 2")))
    }

    @Test
    fun durationPartsAndText() {
        assertEquals(0 to 0, PlaylistDuration.parts(-5))
        assertEquals(0 to 51, PlaylistDuration.parts(51 * 60_000L))
        assertEquals(6 to 51, PlaylistDuration.parts((6 * 60 + 51) * 60_000L))
        assertEquals(0 to 1, PlaylistDuration.parts(30_000))
        assertEquals("51 мин", PlaylistDuration.text(51 * 60_000L))
        assertEquals("6 часов 51 мин", PlaylistDuration.text((6 * 60 + 51) * 60_000L))
        assertEquals("2 часа", PlaylistDuration.text(120 * 60_000L))
    }

    // endregion

    // region PlaylistStore

    @Test
    fun setCopyKeepsEachOccurrenceAndReusesPlaylistChecks() {
        val store = store()
        val list = listOf(track(1), track(2), track(1).copy(title = "Повтор"))
        assertNull(store.createSetCopy("   ", list))
        val id = assertNotNull(store.createSetCopy("  Сет  ", list))
        val saved = assertNotNull(store().playlist(id))
        assertEquals("Сет", saved.name)
        assertEquals(list, saved.tracks)
        assertNull(saved.sourceRef)
        store.roomFor = { count -> count < 1 }
        assertNull(store.createSetCopy("Ещё", list))
        assertEquals(1, store.playlists.value.size)
    }

    @Test
    fun removalPositionsAreLocalAndKeptOnlyForAnUnchangedSequenceWithDuplicates() {
        val store = store()
        val a = track(1)
        val list = listOf(a, a, track(2))
        val ordinary = store.create("Обычный", listOf(a, track(2)))!!
        store.removeAt(listOf(PlaylistSpot(0, a)), ordinary)
        assertFalse("removed_slots" in file.readText())
        for (mode in listOf("restore", "append", "sort", "replace")) {
            val id = store.createSetCopy("Сет", list)!!
            val removed = store.removeAt(listOf(PlaylistSpot(0, a)), id)
            store.rename(id, "Обновлённое имя")
            store.setHidden(id, true)
            val text = file.readText()
            assertTrue(""""removed_slots":[{"before_count":3,"indices":[0]}]""" in text)
            assertEquals(store.playlist(id), store().playlist(id))
            when (mode) {
                "restore" -> store.restore(removed, id)
                "append" -> store.add(listOf(track(3)), id, atStart = false)
                "sort" -> store.setOrder(listOf("sc:2", "sc:1"), id)
                "replace" -> store.applySynced(listOf(SonarPlaylist(id, "Новая версия", listOf(a, track(2)))))
            }
            assertFalse("removed_slots" in file.readText(), mode)
        }
    }

    @Test
    fun createAddRemoveAndPersist() {
        val store = store()
        val id = assertNotNull(store.create("  Дорога  ", listOf(track(1), track(1), track(2))))
        assertTrue(id.startsWith("pl_") && id.length == 19)
        assertEquals(listOf("sc:1", "sc:2"), store.playlist(id)!!.tracks.map { it.ref })
        assertEquals(2, store.add(listOf(track(2), track(3), track(4)), id, atStart = true))
        assertEquals(listOf("sc:3", "sc:4", "sc:1", "sc:2"), store.playlist(id)!!.tracks.map { it.ref })
        store.remove(setOf("sc:1"), id)
        assertTrue(store.contains("sc:3", id))
        assertFalse(store.contains("sc:1", id))
        store.setHidden(id, true)

        val reopened = store()
        assertEquals(store.playlists.value, reopened.playlists.value)
        assertEquals("Дорога", reopened.playlist(id)!!.name)
        assertTrue(reopened.playlist(id)!!.hidden)
        assertFalse(reopened.degraded)
    }

    @Test
    fun emptyNameIsRejectedAndNewestFirst() {
        val store = store()
        assertNull(store.create("   "))
        val a = store.create("A")!!
        val b = store.create("B")!!
        assertEquals(listOf(b, a), store.playlists.value.map { it.id })
        store.rename(a, "  ")
        assertEquals("A", store.playlist(a)!!.name)
        store.rename(a, "Новое")
        assertEquals("Новое", store.playlist(a)!!.name)
    }

    @Test
    fun updatedAtMovesOnEditButNotOnNoOp() {
        val store = store()
        val id = store.create("A", listOf(track(1)))!!
        val created = store.playlist(id)!!
        assertEquals(created.createdAt, created.updatedAt)
        assertEquals(0, store.add(listOf(track(1)), id, atStart = false))
        assertEquals(created.updatedAt, store.playlist(id)!!.updatedAt)
        store.rename(id, "B")
        assertTrue(store.playlist(id)!!.updatedAt > created.updatedAt)
        assertEquals(created.createdAt, store.playlist(id)!!.createdAt)
    }

    @Test
    fun removeAtAndRestoreRoundTrip() {
        val store = store()
        val original = listOf(track(1), track(2), track(1), track(3))
        val id = store.create("A")!!
        store.applySynced(upsert = listOf(store.playlist(id)!!.copy(tracks = original)))
        val removed = store.removeAt(listOf(PlaylistSpot(2, track(1)), PlaylistSpot(1, track(9))), id)
        assertEquals(listOf(2), removed.map { it.index })
        assertEquals(listOf("sc:1", "sc:2", "sc:3"), store.playlist(id)!!.tracks.map { it.ref })
        assertEquals(1, store.restore(removed, id))
        assertEquals(original, store.playlist(id)!!.tracks)
        assertEquals(emptyList(), store.removeAt(listOf(PlaylistSpot(1, track(9))), id))
        assertEquals(0, store.restore(emptyList(), id))
        assertEquals(0, store.restore(removed, "нет"))
    }

    @Test
    fun setOrderReordersAndSkipsSame() {
        val store = store()
        val id = store.create("A", listOf(track(1), track(2), track(3)))!!
        val before = store.playlist(id)!!.updatedAt
        store.setOrder(listOf("sc:1", "sc:2", "sc:3"), id)
        assertEquals(before, store.playlist(id)!!.updatedAt)
        store.setOrder(listOf("sc:3", "sc:1"), id)
        assertEquals(listOf("sc:3", "sc:1"), store.playlist(id)!!.tracks.map { it.ref })
    }

    @Test
    fun deleteAndSourceLookup() {
        val store = store()
        val id = store.create("Импорт", sourceRef = "scpl:5")!!
        assertEquals(id, store.playlistBySource("scpl:5")!!.id)
        store.delete(id)
        assertNull(store.playlist(id))
        assertNull(store.playlistBySource("scpl:5"))
        store.delete("нет")
    }

    @Test
    fun coversAreUniqueAndAtMostFour() {
        val store = store()
        val tracks = (1..6).map { track(it, cover = "https://c/$it.jpg") }
        val id = store.create("A", tracks)!!
        assertEquals(4, store.playlist(id)!!.covers.size)
        val two = store.create("B", tracks.take(2))!!
        assertEquals(listOf("https://c/1.jpg"), store.playlist(two)!!.covers)
    }

    @Test
    fun savedAlbumsAndFollowedArtistsToggleAndPersist() {
        val store = store()
        val album = Album(ref = "scalb:1", title = "Альбом", artist = "A")
        val artist = Artist(ref = "sca:1", name = "Артист")
        assertTrue(store.toggleSave(album))
        assertTrue(store.isSaved("scalb:1"))
        assertTrue(store.toggleFollow(artist))
        assertTrue(store.isFollowed("sca:1"))

        val reopened = store()
        assertTrue(reopened.isSaved("scalb:1"))
        assertTrue(reopened.isFollowed("sca:1"))
        assertFalse(reopened.toggleSave(album))
        assertFalse(reopened.toggleFollow(artist))
        assertFalse(reopened.isSaved("scalb:1"))
        assertFalse(store().isFollowed("sca:1"))
    }

    @Test
    fun fileUsesIosKeys() {
        val store = store()
        store.create("A", listOf(track(1)), sourceRef = "scpl:1")
        store.toggleSave(Album(ref = "scalb:1", title = "X", artist = "A"))
        val text = file.readText()
        for (key in listOf("\"source_ref\"", "\"created_at\"", "\"updated_at\"", "\"added_at\"", "\"duration_ms\"")) {
            assertTrue(text.contains(key), key)
        }
    }

    @Test
    fun readsIosFileWithoutAlbumsAndArtists() {
        file.parentFile!!.mkdirs()
        file.writeText(
            """{"playlists":[{"id":"pl_1","name":"П","tracks":[],"hidden":false,"created_at":5,"updated_at":6,
            "owner":"me","collaborators":["bob"]}]}""",
        )
        val store = store()
        val playlist = store.playlist("pl_1")!!
        assertEquals(5L, playlist.createdAt)
        assertTrue(playlist.isCollab)
        assertTrue(playlist.owned("me"))
        assertFalse(playlist.owned("bob"))
        assertTrue(store.albums.value.isEmpty())
        assertFalse(store.degraded)
    }

    @Test
    fun brokenFileIsDegradedAndNeverOverwritten() {
        file.parentFile!!.mkdirs()
        file.writeText("{не json")
        val store = store()
        assertTrue(store.degraded)
        assertNotNull(store.create("В памяти"))
        store.toggleSave(Album(ref = "scalb:1", title = "X", artist = "A"))
        assertEquals("{не json", file.readText())
        assertEquals(1, store.playlists.value.size)
    }

    @Test
    fun writesAtomicallyWithoutLeftoverTempFile() {
        val store = store()
        store.create("A")
        assertTrue(file.exists())
        assertFalse(File(file.parentFile!!, "collections.json.tmp").exists())
    }

    @Test
    fun onChangeFiresOnRealChangesOnly() {
        val store = store()
        var calls = 0
        store.onChange = { calls++ }
        val id = store.create("A", listOf(track(1)))!!
        assertEquals(1, calls)
        store.add(listOf(track(1)), id, atStart = false)
        store.delete("нет")
        store.rename(id, " ")
        assertEquals(1, calls)
        store.rename(id, "B")
        store.toggleSave(Album(ref = "scalb:1", title = "X", artist = "A"))
        assertEquals(3, calls)
    }

    @Test
    fun writerRunsOffCallerAndCoalescesToLatestSnapshot() {
        val queue = ArrayDeque<Runnable>()
        val store = PlaylistStore(file, now = { clock++ }, writer = { queue.add(it) })
        val id = store.create("A")!!
        store.rename(id, "B")
        assertFalse(file.exists())
        queue.forEach { it.run() }
        assertEquals("B", PlaylistStore(file, writer = direct).playlist(id)!!.name)
    }

    // endregion

    // region Синк

    @Test
    fun applySyncedPlaylistsReplacesInsertsByCreatedAtAndRemoves() {
        val store = store()
        val a = SonarPlaylist("a", "A", createdAt = 10)
        val c = SonarPlaylist("c", "C", createdAt = 30)
        store.applySynced(upsert = listOf(a, c))
        assertEquals(listOf("c", "a"), store.playlists.value.map { it.id })
        store.applySynced(upsert = listOf(SonarPlaylist("b", "B", createdAt = 20), a.copy(name = "A2")))
        assertEquals(listOf("c", "b", "a"), store.playlists.value.map { it.id })
        assertEquals("A2", store.playlist("a")!!.name)
        store.applySynced(upsert = emptyList(), remove = setOf("c"))
        assertEquals(listOf("b", "a"), store.playlists.value.map { it.id })
        assertEquals(store.playlists.value, store().playlists.value)
    }

    @Test
    fun applySyncedWithoutChangeDoesNotWriteOrNotify() {
        val store = store()
        val a = SonarPlaylist("a", "A", createdAt = 10)
        store.applySynced(upsert = listOf(a))
        val stamp = file.lastModified()
        file.delete()
        var calls = 0
        store.onChange = { calls++ }
        store.applySynced(upsert = listOf(a))
        store.applySynced(upsert = emptyList(), remove = setOf("нет"))
        assertFalse(file.exists())
        assertEquals(0, calls)
        assertTrue(stamp > 0)
    }

    @Test
    fun applySyncedAlbumsAndArtistsOrderByAddedAtAndKeepMissing() {
        val store = store()
        val a1 = SavedAlbum(Album(ref = "scalb:1", title = "1", artist = "A"), addedAt = 10)
        val a2 = SavedAlbum(Album(ref = "scalb:2", title = "2", artist = "A"), addedAt = 20)
        val f1 = FollowedArtist(Artist(ref = "sca:1", name = "x"), addedAt = 5)
        store.applySynced(upsertAlbums = listOf(a1, a2), upsertArtists = listOf(f1))
        assertEquals(listOf("scalb:2", "scalb:1"), store.albums.value.map { it.album.ref })
        // обновлённое addedAt меняет место; чего нет в пачке — остаётся
        store.applySynced(upsertAlbums = listOf(a1.copy(addedAt = 30)))
        assertEquals(listOf("scalb:1", "scalb:2"), store.albums.value.map { it.album.ref })
        assertTrue(store.isFollowed("sca:1"))
        store.applySynced(removeAlbums = setOf("scalb:2"), removeArtists = setOf("sca:1"))
        assertEquals(listOf("scalb:1"), store.albums.value.map { it.album.ref })
        assertFalse(store.isFollowed("sca:1"))
        val reopened = store()
        assertEquals(store.albums.value, reopened.albums.value)
    }

    // endregion
}
