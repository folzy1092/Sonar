package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Шапка, пустой экран и «убрать свайпом → Отменить» у Любимых и своего плейлиста. */
class TrackListLogicTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("track-list").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun track(n: Int, duration: Int = 60_000) = Track(ref = "sc:$n", title = "T$n", artist = "A$n", durationMs = duration)

    private fun playlists() = PlaylistStore(File(dir, "collections.json"), writer = Executor { it.run() })

    @Test
    fun `playlist management follows current signed in owner without granting tools to collaborators`() {
        val store = playlists()
        val local = store.playlist(store.create("Local")!!)!!
        val shared = local.copy(owner = "test_owner", collaborators = listOf("test_guest"))
        assertEquals(true, TrackListLogic.showOwnerMenu(local, null, false))
        assertEquals(true, TrackListLogic.showOwnerMenu(shared, "test_owner", false))
        assertEquals(false, TrackListLogic.showOwnerMenu(shared, "test_guest", false))
        assertEquals(false, TrackListLogic.showOwnerMenu(shared, null, false))
        assertEquals(false, TrackListLogic.showOwnerMenu(shared, "test_owner", true))
    }

    // region шапка

    @Test
    fun `playlist count line carries duration`() {
        val store = playlists()
        val id = store.create("Дорога", listOf(track(1, 51 * 60_000), track(2, 6 * 60 * 60_000)))!!

        assertEquals("2 трека, 6 часов 51 мин", TrackListLogic.countLine(store.playlist(id)!!))
    }

    @Test
    fun `empty playlist count line has no duration`() {
        val store = playlists()
        val id = store.create("Пусто")!!

        assertEquals("0 треков", TrackListLogic.countLine(store.playlist(id)!!))
    }

    @Test
    fun `liked count line is just the number`() {
        assertEquals("1 трек", TrackListLogic.countLine(1, durationMs = 5_000_000, withDuration = false))
        assertEquals("221 трек", TrackListLogic.countLine(221, durationMs = 0, withDuration = false))
    }

    // endregion

    // region ключи и пусто

    @Test
    fun `keys stay unique for repeated refs`() {
        val keys = TrackListLogic.keys(listOf(track(1), track(2), track(1), track(1)))

        assertEquals(listOf("sc:1", "sc:2", "sc:1#2", "sc:1#3"), keys)
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `empty kind depends on the list`() {
        assertEquals(ListEmpty.Liked, TrackListLogic.emptyKind(emptyList(), liked = true))
        assertEquals(ListEmpty.Playlist, TrackListLogic.emptyKind(emptyList(), liked = false))
        assertNull(TrackListLogic.emptyKind(listOf(track(1)), liked = true))
    }

    @Test
    fun `offline filter does not make a populated collection look new`() {
        for (liked in listOf(true, false)) {
            assertEquals(ListEmpty.Offline, TrackListLogic.emptyKind(emptyList(), liked, filteredOffline = true))
            assertNull(TrackListLogic.emptyKind(listOf(track(1)), liked, filteredOffline = true))
        }
    }

    // endregion

    // region удаление и «Отменить»

    @Test
    fun `liked removal can be undone to the same place`() {
        val library = LibraryStore(persistence = null)
        listOf(track(3), track(2), track(1)).forEach { library.toggleLike(it) }
        val before = library.liked.value.map { it.ref }
        val backend = TrackListBackend.liked(library)

        val undo = TrackListLogic.undoFor(backend.remove(1, library.liked.value[1]))

        assertNotNull(undo)
        assertEquals(before - before[1], library.liked.value.map { it.ref })
        assertEquals(before[1], undo.track.ref)
        backend.restore(undo.spots)
        assertEquals(before, library.liked.value.map { it.ref })
    }

    @Test
    fun `playlist removal can be undone to the same place`() {
        val store = playlists()
        val id = store.create("Дорога", listOf(track(1), track(2), track(3)))!!
        val backend = TrackListBackend.playlist(store, id)

        val undo = TrackListLogic.undoFor(backend.remove(1, track(2)))

        assertNotNull(undo)
        assertEquals(listOf("sc:1", "sc:3"), store.playlist(id)!!.tracks.map { it.ref })
        assertEquals(1, backend.restore(undo.spots))
        assertEquals(listOf("sc:1", "sc:2", "sc:3"), store.playlist(id)!!.tracks.map { it.ref })
    }

    @Test
    fun `removing a spot that is not there gives no undo`() {
        val store = playlists()
        val id = store.create("Дорога", listOf(track(1)))!!
        val backend = TrackListBackend.playlist(store, id)

        assertNull(TrackListLogic.undoFor(backend.remove(5, track(9))))
        assertEquals(0, backend.restore(emptyList()))
        assertEquals(listOf("sc:1"), store.playlist(id)!!.tracks.map { it.ref })
    }

    @Test
    fun `undo points at the removed track`() {
        val undo = TrackListLogic.undoFor(listOf(PlaylistSpot(2, track(7))))

        assertEquals("sc:7", undo?.track?.ref)
        assertNull(TrackListLogic.undoFor(emptyList()))
    }

    // endregion
}
