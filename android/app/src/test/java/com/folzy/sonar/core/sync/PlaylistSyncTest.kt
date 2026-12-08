package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.number
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

// Сценарии плейлистов из `ios/SonarTests/StoreAdaptersTests.swift`: позиции, перенос одного трека, чужие элементы, удаление.

class PlaylistSyncTest {
    private val server = MemorySyncServer()
    private val a = StoreDevice("dev-a")
    private val b = StoreDevice("dev-b")

    private fun both() = runBlocking {
        a.sync(server)
        b.sync(server)
        a.sync(server)
    }

    private fun StoreDevice.refs(id: String): List<String> = playlists.playlist(id)?.tracks?.map { it.ref }.orEmpty()

    private fun position(id: String, ref: String): Double =
        server.value("playlist_item", PlaylistOrder.itemId(id, ref))!!["position"].number!!

    @Test
    fun playlistWithTracksArrivesInOrder() {
        val id = a.playlists.create("Дорога", (1..4).map(::testTrack))!!

        both()

        assertEquals("Дорога", b.playlists.playlist(id)?.name)
        assertEquals(listOf("sc:1", "sc:2", "sc:3", "sc:4"), b.refs(id))
    }

    @Test
    fun positionsAreAscendingInTheServer() {
        val id = a.playlists.create("P", (1..3).map(::testTrack))!!

        both()

        assertTrue(position(id, "sc:1") < position(id, "sc:2"))
        assertTrue(position(id, "sc:2") < position(id, "sc:3"))
    }

    @Test
    fun movingOneTrackChangesOnlyItsRow() {
        val id = a.playlists.create("P", (1..4).map(::testTrack))!!
        both()
        val before = (1..4).associate { "sc:$it" to server.value("playlist_item", PlaylistOrder.itemId(id, "sc:$it")) }
        a.tick()

        a.playlists.setOrder(listOf("sc:1", "sc:3", "sc:2", "sc:4"), id)
        both()

        assertEquals(listOf("sc:1", "sc:3", "sc:2", "sc:4"), b.refs(id))
        val after = (1..4).associate { "sc:$it" to server.value("playlist_item", PlaylistOrder.itemId(id, "sc:$it")) }
        val changed = before.keys.filter { before[it] != after[it] }
        assertEquals(1, changed.size, "перенос — одна строка, а не весь плейлист: $changed")
    }

    @Test
    fun addedTrackAtStartGoesFirstOnTheOtherDevice() {
        val id = a.playlists.create("P", (1..2).map(::testTrack))!!
        both()
        a.tick()

        a.playlists.add(listOf(testTrack(9)), id, atStart = true)
        both()

        assertEquals(listOf("sc:9", "sc:1", "sc:2"), b.refs(id))
    }

    @Test
    fun removedTrackDisappearsOnTheOtherDevice() {
        val id = a.playlists.create("P", (1..3).map(::testTrack))!!
        both()
        a.tick()

        a.playlists.remove(setOf("sc:2"), id)
        both()

        assertEquals(listOf("sc:1", "sc:3"), b.refs(id))
        assertEquals(JsonNull, server.value("playlist_item", PlaylistOrder.itemId(id, "sc:2")))
    }

    @Test
    fun renameAndHideTravel() {
        val id = a.playlists.create("Старое", listOf(testTrack(1)))!!
        both()
        a.tick()

        a.playlists.rename(id, "Новое")
        a.playlists.setHidden(id, true)
        both()

        assertEquals("Новое", b.playlists.playlist(id)?.name)
        assertEquals(true, b.playlists.playlist(id)?.hidden)
    }

    @Test
    fun deletedPlaylistDisappearsWithItsTracks() {
        val id = a.playlists.create("P", (1..2).map(::testTrack))!!
        both()
        assertNotNull(b.playlists.playlist(id))
        a.tick()

        a.playlists.delete(id)
        both()

        assertNull(b.playlists.playlist(id))
        assertEquals(JsonNull, server.value("playlist", id))
        assertEquals(JsonNull, server.value("playlist_item", PlaylistOrder.itemId(id, "sc:1")))
    }

    @Test
    fun appliedPlaylistsAreNotPublishedBack() {
        a.playlists.create("P", (1..3).map(::testTrack))
        runBlocking { a.sync(server) }

        runBlocking { b.sync(server) }

        assertEquals(0, b.engine.pendingCount)
        assertEquals(0, b.engine.scan())
    }

    @Test
    fun itemArrivingBeforeItsPlaylistWaitsForIt() {
        // элемент с ПК пришёл первым: ждёт в журнале «чужим» и встаёт, когда придёт плейлист
        val pc = SyncDevice("pc", tempDir(), settings = MapAdapter("playlist"), likes = MapAdapter("playlist_item"))
        val item = SonarJson.parseToJsonElement(
            """{"playlist_id":"pl_pc","ref":"sc:5","position":1,"added_at":1,"track":{"ref":"sc:5","title":"T5","artist":"A5"}}""",
        )
        pc.likes.values["pi_x"] = item
        runBlocking { pc.sync(server) }
        runBlocking { b.sync(server) }
        assertNull(b.playlists.playlist("pl_pc"))

        pc.tick()
        pc.settings.values["pl_pc"] = SonarJson.parseToJsonElement(
            """{"name":"С ПК","hidden":false,"source_ref":null,"created_at":1,"updated_at":1}""",
        )
        runBlocking { pc.sync(server) }
        runBlocking { b.sync(server) }

        assertEquals(listOf("sc:5"), b.refs("pl_pc"))
        assertEquals("С ПК", b.playlists.playlist("pl_pc")?.name)
    }

    // --- PlaylistOrder

    @Test
    fun positionsKeepKnownAndFillGaps() {
        val positions = PlaylistOrder.positions(listOf(1.0, null, 2.0, null))

        assertEquals(1.0, positions[0])
        assertEquals(2.0, positions[2])
        assertTrue(positions[1] > 1.0 && positions[1] < 2.0)
        assertTrue(positions[3] > 2.0)
        assertTrue(positions.zipWithNext().all { (x, y) -> x < y })
    }

    @Test
    fun positionsOfAllNewStartFromZero() {
        assertEquals(listOf(0.0, 1.0, 2.0), PlaylistOrder.positions(listOf(null, null, null)))
        assertEquals(emptyList(), PlaylistOrder.positions(emptyList()))
    }

    @Test
    fun movedItemIsTheOnlyOneToGetNewPosition() {
        // [3, 1, 2]: известные 3.0 1.0 2.0 — якорь 1.0, 2.0; тройка переезжает
        val positions = PlaylistOrder.positions(listOf(3.0, 1.0, 2.0))

        assertEquals(listOf(1, 2), PlaylistOrder.longestIncreasing(listOf(3.0, 1.0, 2.0)))
        assertEquals(1.0, positions[1])
        assertEquals(2.0, positions[2])
        assertTrue(positions[0] < 1.0)
    }

    @Test
    fun wholePositionIsWrittenAsInteger() {
        assertEquals(JsonPrimitive(3L), PlaylistOrder.json(3.0))
        assertEquals(JsonPrimitive(1.5), PlaylistOrder.json(1.5))
    }

    @Test
    fun itemIdIsStableAndDistinct() {
        val id = PlaylistOrder.itemId("pl_1", "sc:1")

        assertEquals(id, PlaylistOrder.itemId("pl_1", "sc:1"))
        assertNotEquals(id, PlaylistOrder.itemId("pl_1", "sc:2"))
        assertNotEquals(id, PlaylistOrder.itemId("pl_2", "sc:1"))
        assertTrue(id.startsWith("pi_"))
    }
}
