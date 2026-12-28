package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.util.concurrent.Executor
import kotlin.test.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaylistQueueTest {
    @get:Rule val dir = TemporaryFolder()
    private var limited = false
    private var generation = 4L
    private val store by lazy {
        PlaylistStore(File(dir.root, "playlists"), writer = Executor { it.run() }).also {
            it.limited = { limited }
            it.ownerGeneration = { generation }
        }
    }
    private fun track(row: Int) = Track("sc:$row", "Песня $row", "Исполнитель", durationMs = 120_000)
    private val songs = (1..2000).map { track(if (it in 500..501) 499 else it) }
    private val id by lazy { store.createSetCopy("Список", songs)!! }
    private fun selection() = store.selection(store.playlist(id)!!, generation, false)
    private fun library() = QueueLibrary(store, false) { true }

    private fun queue(row: Int, shown: List<Int> = songs.indices.toList()): QueueModel<Track> {
        val list = selection()
        val indices = list.access.queue(shown)
        return QueueModel(indices.map(list.list.tracks::get), indices.indices.toList(), indices.indexOf(row - 1),
            list.queueOrigins(indices, shown))
    }

    private fun QueueModel<Track>.rowId(position: Int = pos) = origins.playlists[order[position]]?.itemId
    private fun QueueModel<Track>.queueId() = origins.playlists[order[pos]]!!.queueId
    private fun QueueModel<Track>.snapshot(): PlaybackSnapshot {
        val built = PlaybackSnapshot.build("user", 4, 1, items, order, pos, 42_000, true, RepeatMode.All, "Список", origins = origins)!!
        val encoded = PlaybackSnapshot.encode(built)
        assertNull(PlaybackSnapshot.parse(encoded, "other"))
        return PlaybackSnapshot.parse(encoded, "user")!!
    }

    @Test fun aFilteredSliceCannotInviteAutoplayAcrossTheLimit() {
        val slice = queue(500, listOf(498, 499))
        assertFalse(slice.origins.hasRestrictedSource(library()))
        limited = true
        assertTrue(slice.origins.hasRestrictedSource(library()))
        assertFalse(QueueOrigins().hasRestrictedSource(library()))
    }

    @Test fun borderUsesSavedOccurrenceForNextPreviousAndBothRepeatModes() {
        val full = queue(499)
        assertSame(full, full.checked(library(), null, false).queue)
        limited = true
        val free = full.checked(library(), full.queueId(), false)
        val playable = free.queue
        assertEquals(500, playable.order.size)
        assertNull(free.finishing)
        assertEquals(498, playable.pos)
        assertEquals(full.rowId(498), playable.rowId())
        assertEquals(full.rowId(499), playable.rowId(499))
        assertNotEquals(full.rowId(500), playable.rowId(499))
        assertEquals(499, PlaybackPlan.preloadPos(playable.pos, 500, RepeatMode.Off))
        assertNull(PlaybackPlan.preloadPos(499, 500, RepeatMode.Off))
        assertNull(QueueMath.nextPos(499, 500, RepeatMode.Off, true))
        assertEquals(0, PlaybackPlan.preloadPos(499, 500, RepeatMode.All))
        assertTrue(PlaybackPlan.loopsCurrent(499, 500, RepeatMode.One))
        assertEquals(PreviousAction.GoTo(498), PlaybackPlan.previous(0, 499, 500, RepeatMode.Off))
        assertEquals(2000, store.playlist(id)!!.tracks.size)
    }

    @Test fun lockedRowCanOnlyFinishItsOwnUninterruptedPlayback() {
        val active = queue(501)
        val copy = active.enqueue(songs[500], false, selection().origin(500))
        limited = true
        val playing = copy.checked(library(), active.queueId(), false)
        assertEquals(501, playing.queue.order.size)
        assertEquals(active.queueId(), playing.finishing)
        assertTrue(copy.checked(library(), copy.origins.playlists.getValue(2000).queueId, false).currentRemoved)
        val paused = playing.queue.checked(library(), null, false)
        assertTrue(paused.currentRemoved)
        assertNull(paused.finishing)
        assertEquals(500, paused.queue.order.size)
        assertEquals(active.rowId(499), paused.queue.rowId())
        assertFalse(paused.queue.origins.playlists.values.any { it.queueId == active.queueId() })
        val fromDisk = playing.queue.snapshot()
        val restored = QueueRestore.plan(fromDisk, RestoreMode.QUEUE) { true }!!
        val checked = QueueModel(restored.tracks, restored.order, restored.pos, restored.origins).checked(library(), null, false)
        assertTrue(checked.currentRemoved)
        assertEquals(paused.queue.rowId(), checked.queue.rowId())
        val single = QueueRestore.plan(fromDisk, RestoreMode.TRACK) { true }!!
        assertTrue(QueueModel(single.tracks, single.order, single.pos, single.origins).checked(library(), null, false).queue.order.isEmpty())
    }

    @Test fun removingAndUndoingFirstRowRefreshesOnlyTheOriginalSegment() {
        val original = queue(499)
        limited = true
        val first = original.checked(library(), null, false).queue.enqueue(track(499), false)
        val old = library()
        val removed = store.removeAt(listOf(PlaylistSpot(0, songs[0])), id)
        assertFalse(old.current())
        val promoted = first.checked(library(), first.queueId(), false).queue
        assertEquals(first.queueId(), promoted.queueId())
        assertEquals(497, promoted.pos)
        assertEquals(original.rowId(500), promoted.rowId(499))
        assertEquals(501, promoted.order.size)
        assertNull(promoted.rowId(500))
        assertEquals(1, store.restore(removed, id))
        val undo = promoted.checked(library(), null, false).queue
        assertEquals(first.queueId(), undo.queueId())
        assertEquals(original.rowId(499), undo.rowId(undo.pos + 1))
        assertNull(undo.rowId(undo.pos + 2))
        assertTrue(undo.origins.manual.contains(undo.order.last()))
        assertEquals(501, undo.order.size)
    }

    @Test fun manualAndIndependentOccurrencesSurviveShufflingAndOfflineRestore() {
        val active = queue(499, listOf(0, 498, 499, 500, 501))
            .enqueue(track(499), false)
            .enqueue(track(499), true, selection().origin(500))
        val mixed = active.copy(order = listOf(0, 1, 6, 3, 5, 2, 4))
        val saved = mixed.snapshot()
        val restore = QueueRestore.plan(saved, RestoreMode.QUEUE, true) { it.ref == "sc:499" }!!
        limited = true
        val checked = QueueModel(restore.tracks, restore.order, restore.pos, restore.origins)
            .checked(QueueLibrary(store, true) { it == "sc:499" }, null, true)
        assertFalse(checked.currentRemoved)
        assertEquals(42_000L, restore.positionMs)
        assertEquals(mixed.queueId(), checked.queue.queueId())
        assertEquals(3, checked.queue.order.size)
        assertNull(checked.queue.rowId(1))
        assertEquals(1, checked.queue.origins.manual.size)
        assertEquals(mixed.rowId(5), checked.queue.rowId(2))
        val allowedIds = selection().access.ids.take(500).toSet()
        assertTrue(checked.queue.origins.playlists.values.all { it.itemId in allowedIds })
        assertEquals(setOf(1), checked.queue.origins.inOrder(checked.queue.order).manual)
    }

    @Test fun renewalRespectsSearchAndManualRemovalAndDoesNotRestart() {
        val full = queue(499, listOf(498, 499, 500, 598))
        limited = true
        val free = full.checked(library(), null, false).queue.removeUpcoming(0)
        assertEquals(1, free.order.size)
        limited = false
        val back = free.checked(library(), null, false)
        assertFalse(back.currentRemoved)
        assertEquals(full.queueId(), back.queue.queueId())
        assertEquals(listOf(full.rowId(), full.rowId(2), full.rowId(3)), back.queue.order.indices.map { back.queue.rowId(it) })
        assertSame(back.queue, back.queue.checked(library(), null, false).queue)
    }

    @Test fun longSnapshotWindowRemapsPlaylistIdsAndKeepsIndependentTail() {
        val entire = queue(501)
        val extra = List(600) { track(499) }
        val expanded = entire.append(extra)
        val cut = expanded.snapshot()
        assertEquals(PlaybackSnapshot.MAX_TRACKS, cut.order.size)
        assertEquals(50, cut.pos)
        assertEquals(entire.queueId(), cut.playlistOrigins.getValue(cut.order[cut.pos]).queueId)
        limited = true
        val restored = QueueModel(cut.tracks, cut.order, cut.pos, cut.origins).checked(library(), null, false)
        assertTrue(restored.currentRemoved)
        assertEquals(50, restored.queue.pos)
        assertEquals(50, restored.queue.origins.playlists.size)
        assertNull(restored.queue.rowId())
        assertEquals(450, restored.queue.origins.manual.size)
        val duplicate = cut.copy(playlistOrigins = cut.playlistOrigins + (0 to cut.playlistOrigins.getValue(1)))
        assertNull(PlaybackSnapshot.parse(PlaybackSnapshot.encode(duplicate), "user"))
    }

    @Test fun disabledLimitLeavesAlreadyQueuedRowsAloneAfterLibraryEdit() {
        val before = queue(501)
        val selected = before.queueId()
        val storeVersion = library()
        store.removeAt(listOf(PlaylistSpot(500, songs[500])), id)
        assertFalse(storeVersion.current())
        assertSame(before, before.checked(library(), selected, false).queue)
        limited = true
        val updated = before.checked(library(), selected, false)
        assertTrue(updated.currentRemoved)
        assertNull(updated.finishing)
        assertEquals(500, updated.queue.order.size)
    }

    @Test fun unrelatedRefCannotUseGraceFromAnOccurrenceWhoseIdWasReused() {
        val full = queue(501, listOf(500))
        val different = full.copy(items = listOf(track(678)))
        limited = true
        val result = different.checked(library(), different.queueId(), false)
        assertNull(result.finishing)
        assertTrue(result.currentRemoved)
        assertTrue(result.queue.order.isEmpty())
    }

    @Test fun independentRowsHaveNoInheritedLimitAndTheOldProfileCannotStart() {
        val source = queue(501, listOf(500)).enqueue(track(499), false)
        val stale = library()
        generation++
        assertSame(source, source.checked(library(), null, false).queue)
        assertFalse(library().allows(source.origins.playlists.getValue(0), track(499)))
        limited = true
        val current = library()
        assertFalse(stale.current())
        assertFalse(current.allows(source.origins.playlists.getValue(0), track(499)))
        val checked = source.checked(current, source.queueId(), false)
        assertTrue(checked.currentRemoved)
        assertNull(checked.finishing)
        assertEquals(listOf(track(499)), checked.queue.ordered)
        assertEquals(setOf(0), checked.queue.origins.manual)
        val legacy = source.copy(origins = QueueOrigins())
        assertSame(legacy, legacy.checked(current, null, false).queue)
    }
}
