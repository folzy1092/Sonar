package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Test

class AddToPlaylistLogicTest {
    private lateinit var dir: File
    private val direct = Executor { it.run() }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("add-to-playlist").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun track(n: Int) = Track(ref = "sc:$n", title = "T$n", artist = "A$n")

    private fun store() = PlaylistStore(File(dir, "collections.json"), writer = direct)

    @Test
    fun tapAddsTrackToEmptyPlaylist() {
        val store = store()
        val id = store.create("Дорога")!!
        assertEquals(AddOutcome.Added, AddToPlaylistLogic.tap(store, id, track(1)))
        assertEquals(listOf("sc:1"), store.playlist(id)!!.tracks.map { it.ref })
    }

    @Test
    fun secondTapRemovesInsteadOfDuplicating() {
        val store = store()
        val id = store.create("Дорога", listOf(track(1)))!!
        assertEquals(AddOutcome.Removed, AddToPlaylistLogic.tap(store, id, track(1)))
        assertEquals(emptyList(), store.playlist(id)!!.tracks)
    }

    @Test
    fun newTrackGoesToTheStartAndOthersStay() {
        val store = store()
        val id = store.create("Дорога", listOf(track(1)))!!
        AddToPlaylistLogic.tap(store, id, track(2))
        assertEquals(listOf("sc:2", "sc:1"), store.playlist(id)!!.tracks.map { it.ref })
    }

    @Test
    fun tapOnlyTouchesChosenPlaylist() {
        val store = store()
        val first = store.create("Один")!!
        val second = store.create("Два")!!
        AddToPlaylistLogic.tap(store, second, track(1))
        assertEquals(emptyList(), store.playlist(first)!!.tracks)
        assertEquals(1, store.playlist(second)!!.tracks.size)
    }

    @Test
    fun createWithMakesPlaylistWithTrack() {
        val store = store()
        assertEquals("Новый", AddToPlaylistLogic.createWith(store, "  Новый ", track(3)))
        assertEquals(listOf("sc:3"), store.playlists.value.single().tracks.map { it.ref })
    }

    @Test
    fun createWithBlankNameCreatesNothing() {
        val store = store()
        assertNull(AddToPlaylistLogic.createWith(store, "   ", track(3)))
        assertEquals(0, store.playlists.value.size)
    }

    @Test fun additionPositionOnlyAffectsNewEntries() {
        val store = store()
        val id = store.create("Список")!!
        for (i in 1..3) AddToPlaylistLogic.tap(store, id, track(i), atStart = i != 2)
        assertEquals(listOf("sc:3", "sc:1", "sc:2"), store.playlist(id)!!.tracks.map { it.ref })
        assertEquals(AddOutcome.Removed, AddToPlaylistLogic.tap(store, id, track(1), atStart = false))
        assertEquals(listOf("sc:3", "sc:2"), store.playlist(id)!!.tracks.map { it.ref })
    }
}
