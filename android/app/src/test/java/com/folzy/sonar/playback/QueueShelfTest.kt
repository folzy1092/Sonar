package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test

class QueueShelfTest {
    private val root = Files.createTempDirectory("queue-shelf").toFile()
    private val shelf = QueueShelf(root, "server", "owner")
    private val track = Track("sc:1", "A", "Test", durationMs = 90_000, url = "temporary")
    private val items = listOf(track, track.copy(ref = "sc:2", title = "B"), track)
    private val capture = QueueCapture(items, listOf(1, 2, 0), 1, 24_518, true, RepeatMode.All,
        "pl:demo", QueueOrigins(manual = setOf(0), playlists = mapOf(2 to PlaylistOrigin("demo", "row", 5))))

    @After fun cleanup() { root.deleteRecursively() }

    @Test fun namedSnapshotKeepsExactOccurrenceAndShuffleAcrossRestarts() {
        val label = shelf.save("  Утро  ", capture)
        val another = shelf.save("Вечер", capture.copy(position = 2, time = 54_320))
        val next = QueueShelf(root, "server", "owner")
        assertEquals(setOf("Утро", "Вечер"), next.labels().map { it.name }.toSet())
        val saved = next.open(label)
        assertEquals(listOf(1, 2, 0), saved.order)
        assertEquals(1, saved.pos)
        assertEquals(24_518, saved.positionMs)
        assertEquals(capture.origins, saved.origins)
        assertEquals("pl:demo", saved.context)
        assertTrue(saved.shuffle)
        assertTrue(saved.tracks.all { it.url == null })
        val duplicate = next.open(another)
        assertEquals(2, duplicate.pos)
        assertEquals(54_320, duplicate.positionMs)
        next.delete(another)
        assertEquals(listOf(label), shelf.labels())
    }

    @Test fun unreadableOrStaleSnapshotIsNotAdopted() {
        val label = shelf.save("Лето", capture)
        for (other in listOf(QueueShelf(root, "server", null), QueueShelf(root, "other", "owner"))) {
            assertTrue(other.labels().isEmpty())
            assertFails { other.open(label) }
            assertFails { other.delete(label) }
        }
        assertFails { shelf.save("ЛЕТО", capture) }
        assertFails { shelf.save("x".repeat(81), capture) }
        assertFails { shelf.save("ещё", capture) { false } }
        assertFails { shelf.delete(label) { false } }
        assertFails { shelf.open(label.copy(id = "../queue")) }
        assertFails { shelf.open(label.copy(ms = 0)) }
        assertEquals(listOf(label), shelf.labels())
        val file = root.walk().single { it.extension == "queue" }
        file.writeText(file.readLines().first() + "\n{}")
        assertFails { shelf.open(label) }
    }

    @Test fun missingOccurrenceDoesNotMoveItsSecondOntoAnotherTrack() {
        val saved = shelf.open(shelf.save("Дорога", capture))
        assertNull(saved.reopen(false) { false })
        assertNull(saved.reopen(true) { false })
        val online = checkNotNull(saved.reopen(false) { it.ref == "sc:2" })
        assertEquals(0L, online.positionMs)
        assertEquals(0, online.pos)
        val offline = checkNotNull(saved.reopen(true) { it.ref == "sc:2" })
        assertEquals(listOf(1), offline.order)
        assertEquals(0L, offline.positionMs)
        assertEquals(24_518L, saved.reopen(true) { true }?.positionMs)
    }
}
