package com.folzy.sonar.playback

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test

class QueueWorkspaceTest {
    private fun song(ref: String, album: String? = null) = Track(ref, ref, "Test", album = album?.let { AlbumRef(it, it) })
    private val tracks = listOf("sc:123", "ym:55", "ym:55", "sc:123", "local:тест", "yt:w", "sc:3", "sc:4").map { song(it) }
    private val source = listOf(song("a", "1"), song("a", "1"), song("manual"), song("b", "1"), song("c", "2"), song("d", "1"))
    private val album = QueueModel(source, listOf(1, 2, 0, 3, 4, 5), 0, QueueOrigins(manual = setOf(2)))

    @Test fun planByOccurrencesAndLiveOrderWithoutCrossingAlbumOrAutoplay() {
        assertEquals(4, album.plannedSlot(QueuePlacement.Album, false))
        assertEquals(2, album.plannedSlot(QueuePlacement.Manual, false))
        val shorter = album.copy(origins = album.origins.copy(automatic = setOf(3)))
        assertEquals(3, shorter.plannedSlot(QueuePlacement.Album, false))
        val row = PlaylistOrigin("playlist", "slot", 1)
        val result = album.planned(song("a"), QueuePlacement.Manual, false, row)
        assertEquals(listOf(1, 2, 6, 0, 3, 4, 5), result.order)
        assertEquals(row, result.origins.playlists[6])
        assertEquals(setOf(2, 6), result.origins.manual)
        val batch = listOf(song("sc:91"), song("sc:92"))
        val mixed = album.appended(batch).planned(song("a"), QueuePlacement.Manual, false, row)
        assertEquals(result.ordered + batch, mixed.ordered)
        assertEquals(listOf("a", "manual", "a"), mixed.truncated(1).ordered.map { it.ref })
    }

    @Test fun privateSourcesAndWaitingPlaylistRowsCannotEnterNamedQueue() {
        val source = QueueOrigins(playlists = mapOf(2 to PlaylistOrigin("p", "a", 4)))
        assertFalse(source.visibleInShelf(setOf("p")))
        assertTrue(source.visibleInShelf(setOf("other")))
        val tail = source.copy(tail = PlaylistTail("pending", setOf("item"), false))
        assertFalse(tail.visibleInShelf(setOf("pending")))
    }

    @Test fun exactRepeatBoundaryAndAcceptedDeck() {
        val q = album.copy(order = listOf(5, 4, 3, 2, 0, 1), pos = 4)
        assertEquals(6, q.plannedSlot(QueuePlacement.Album, false))
        assertEquals(6, QueueMath.nextPos(5, 7, RepeatMode.All, false))
        assertEquals(5, QueueMath.nextPos(5, 7, RepeatMode.One, false))
        assertEquals(6, QueueMath.nextPos(5, 7, RepeatMode.One, true))
        assertEquals(0, QueueMath.nextPos(6, 7, RepeatMode.All, false))
        assertNull(q.plannedSlot(QueuePlacement.Manual, false))
        assertEquals(2, album.plannedSlot(QueuePlacement.Next, true))
        assertEquals(listOf(1, 2, 6), album.planned(song("x"), QueuePlacement.Next, true, null).order.take(3))
        val rows = listOf(song("ym:1"), song("ym:2"), song("ym:3"))
        val from = AlbumOrigin.origins("ymalb:8", rows, listOf(0, 1))
        assertEquals(2, QueueModel(rows, listOf(0, 1, 2), 0, from).plannedSlot(QueuePlacement.Album, false))
    }

    @Test fun stableRankAndPinnedOccurrencesAgreeWithDesktop() {
        assertEquals(4175759780u, queueRank("local:тест", 0))
        assertEquals(3008458521u, queueRank("ym:55", 1))
        val q = QueueModel(tracks, listOf(0, 1, 3, 2, 4, 5, 6, 7), 1, QueueOrigins(pinned = setOf(2, 3)))
        assertEquals(listOf(1, 3, 2, 6, 5, 7, 0, 4) to 0, q.reorderPinned(true, false))
        val next = q.copy(order = listOf(0, 1, 4, 3, 2, 5, 6, 7), pos = 2)
        assertEquals(next.order to 2, next.reorderPinned(false, false))
        val base = next.reorderPinned(true, false).first
        for (n in 1..100) {
            val larger = next.appended(List(n) { tracks[it % tracks.size] })
            val result = larger.reorderPinned(true, false).first
            assertEquals(8 + n, result.toSet().size)
            assertEquals(listOf(4, 3, 2), result.take(3))
            assertEquals(base, result.filter { it < 8 })
        }
    }

    @Test fun precisePinsSurviveWaveAndSnapshotAndAreRemappedAfterRemoval() {
        val q = QueueModel(tracks, tracks.indices.toList(), 0, QueueOrigins(automatic = setOf(2, 3), manual = setOf(5)))
        assertSame(q, q.pin(setOf(1), true, true))
        val fixed = q.pin(setOf(2, 5), true, true)
        assertEquals(listOf(0, 1, 2, 5), fixed.order.take(4))
        assertEquals(listOf(0, 1, 2, 5), fixed.reorderPinned(true, true).first.take(4))
        val dropped = fixed.droppingUpcoming { true }
        assertEquals(listOf(tracks[0], tracks[2], tracks[5]), dropped.ordered)
        val trimmed = fixed.truncated(2)
        assertEquals(listOf(0, 1, 2, 3), trimmed.order)
        assertEquals(setOf(2, 3), trimmed.origins.pinned)
        assertEquals(setOf(2), trimmed.origins.automatic)
        assertEquals(setOf(3), trimmed.origins.manual)
        val clear = trimmed.pin(setOf(3), false, false)
        assertEquals(setOf(2), clear.origins.pinned)
        val snapshot = checkNotNull(PlaybackSnapshot.build("id", 0, 1, tracks, fixed.order, 0, 0, true, RepeatMode.Off, null, origins = fixed.origins))
        assertEquals(fixed.origins, PlaybackSnapshot.parse(PlaybackSnapshot.encode(snapshot), "id")?.origins)
        for (bad in listOf(listOf(-1, 2), listOf(3, 3), listOf(0), listOf(1000))) {
            val decoded = checkNotNull(PlaybackSnapshot.parse(PlaybackSnapshot.encode(snapshot.copy(pinnedIndices = bad)), "id"))
            assertTrue(decoded.origins.pinned.isEmpty())
            assertFalse(decoded.origins.manual.isEmpty())
        }
    }
}
