package com.folzy.sonar.core.storage

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.library.AddOutcome
import com.folzy.sonar.features.library.AddToPlaylistLogic
import com.folzy.sonar.features.library.SourceFilter
import com.folzy.sonar.features.library.TrackListLogic
import java.io.File
import java.util.concurrent.Executor
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaylistSelectionTest {
    @get:Rule val dir = TemporaryFolder()
    private val store by lazy { PlaylistStore(File(dir.root, "lists"), writer = Executor { it.run() }) }
    private fun track(n: Int) = Track(ref = "sc:$n", title = "Песня $n", artist = "А")
    private fun list(size: Int = 502) = (1..size).map { if (it == 501) track(50) else track(it) }

    @Test fun repeatedEntryRemovedAndUndoneByExactIdEvenAboveLimit() {
        val songs = list()
        val id = store.createImported("А", songs, "scpl:1", keepRepeats = true)!!
        val before = store.playlist(id)!!
        val ids = store.syncEntryIds(before)!!
        store.limited = { true }
        val selection = store.selection(before, 0, false)
        assertTrue(selection.access.allows(ids[49]))
        assertFalse(selection.access.allows(ids[500]))
        assertEquals(AddOutcome.Multiple, AddToPlaylistLogic.tap(store, id, track(50)))
        val removed = store.removeChecked(listOf(PlaylistSpot(500, track(50))), id, selection)
        assertEquals(ids.filterIndexed { i, _ -> i != 500 }, store.syncEntryIds(store.playlist(id)!!))
        assertFalse(selection.current(store, 0, false))
        assertEquals(1, store.restore(removed, id))
        assertEquals(0, store.restore(removed, id))
        assertEquals(ids, store.syncEntryIds(store.playlist(id)!!))
        assertEquals(songs, store.playlist(id)!!.tracks)
    }

    @Test fun batchRemovalMakesNextSavedRowsPlayableAndUndoDoesNotCrossOwners() {
        val songs = list(2000)
        val id = store.createSetCopy("А", songs)!!
        store.limited = { true }
        val selection = store.selection(store.playlist(id)!!, 0, false)
        val gone = setOf(14, 498, 779)
        val removed = store.removeChecked(gone.map { PlaylistSpot(it, songs[it]) }, id, selection)
        val next = store.selection(store.playlist(id)!!, 0, false)
        assertEquals(selection.access.ids.filterIndexed { i, _ -> i !in gone }.take(500), next.access.ids.take(500))
        assertTrue(next.access.allows(selection.access.ids[501]))
        assertEquals(1997, store.playlist(id)!!.tracks.size)
        store.ownerGeneration = { 2 }
        assertEquals(0, store.restore(removed, id))
        assertEquals(1997, store.playlist(id)!!.tracks.size)
    }

    @Test fun staleMenuRejectsModeProfileAndDuplicatePositionChange() {
        val tracks = listOf(track(1), track(1), track(2))
        val id = store.createSetCopy("А", tracks)!!
        val original = store.playlist(id)!!
        val selection = store.selection(original, 0, false)
        assertFalse(selection.current(store, 1, false))
        assertFalse(selection.current(store, 0, true))
        store.importProfile = { "другой" }
        assertFalse(selection.current(store, 0, false))
        store.importProfile = { null }
        store.limited = { true }
        assertFalse(selection.current(store, 0, false))
        store.limited = { false }
        val reversed = selection.access.ids.toMutableList().also { java.util.Collections.swap(it, 0, 1) }
        store.applySynced(listOf(original), entryIds = mapOf(id to reversed))
        assertFalse(selection.current(store, 0, false))
        assertTrue(store.removeChecked(listOf(PlaylistSpot(0, track(1))), id, selection).isEmpty())
        assertEquals(tracks, store.playlist(id)!!.tracks)
    }

    @Test fun capacityCheckedOnFinalSetAndNotAppliedToCollaborationOrAnotherPlaylist() {
        val id = store.create("А", list(499))!!
        val other = store.create("Б")!!
        store.applySynced(listOf(SonarPlaylist("room", "С друзьями", list(500), owner = "друг")))
        store.limited = { true }
        assertEquals(0, store.add(listOf(track(500),track(501)), id, true))
        assertEquals(1, store.add(listOf(track(499),track(500)), id, true))
        assertEquals(AddOutcome.Full, AddToPlaylistLogic.tap(store, id, track(501)))
        assertEquals(0, store.restore(listOf(PlaylistSpot(0, track(501))), id))
        assertEquals(AddOutcome.Added, AddToPlaylistLogic.tap(store, other, track(501)))
        assertEquals(1, store.add(listOf(track(501)), "room", true))
        assertNull(store.createSetCopy("Лишнее", list(501)))
        assertEquals(AddOutcome.Removed, AddToPlaylistLogic.tap(store, id, track(500)))
        assertEquals(AddOutcome.Added, AddToPlaylistLogic.tap(store, id, track(501)))
        store.limited = { false }
        assertEquals(1, store.add(listOf(track(502)), id, true))
    }

    @Test fun filterAndShuffleCannotPromoteHiddenRowsOrDropAllowedCopies() {
        val songs = (1..900).map { if (it == 501 || it == 900) track(it).copy(title = "Скрыто") else track(it) }
        val id = store.create("А", songs)!!
        store.limited = { true }
        val selected = store.selection(store.playlist(id)!!, 0, true)
        val local = (471..512).map { "sc:$it" }.toSet()
        assertEquals(songs.slice(470..499), selected.playable(local::contains))
        val filtered = TrackListLogic.view(songs, "Скрыто", SourceFilter.All)
        assertEquals(listOf(500,899), filtered)
        assertTrue(selected.access.queue(filtered).isEmpty())
        repeat(8) { seed ->
            val order = selected.access.queue(songs.indices.shuffled(Random(seed)))
            assertEquals((0 until 500).toSet(), order.toSet())
        }
    }

    @Test fun oldListWithoutIdsKeepsTheSurvivingDuplicateAcrossRemovalAndUndo() {
        val tracks = listOf(track(1), track(1), track(2))
        val original = SonarPlaylist("legacy", "До обновления", tracks)
        store.applySynced(listOf(original))
        val selection = store.selection(original, 0, false)
        val gone = store.removeChecked(listOf(PlaylistSpot(0, track(1))), original.id, selection)
        val remaining = store.selection(store.playlist(original.id)!!, 0, false)
        assertEquals(selection.access.ids.drop(1), remaining.access.ids)
        assertEquals(1, store.restore(gone, original.id))
        assertEquals(selection.access.ids, store.selection(store.playlist(original.id)!!, 0, false).access.ids)
    }
}
