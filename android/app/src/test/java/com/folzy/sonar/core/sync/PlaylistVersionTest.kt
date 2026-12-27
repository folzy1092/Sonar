package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.VersionKind
import com.folzy.sonar.core.storage.VersionReview
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.Test

class PlaylistVersionTest {
    @Test
    fun anIdenticalNeighborKeepsItsOwnIdAcrossDeletionComparisonRestoreAndAnotherSync() {
        val server = MemorySyncServer()
        val a = StoreDevice("a")
        val b = StoreDevice("b")
        val repeated = testTrack(1)
        val list = listOf(repeated, repeated, testTrack(3).copy(available = false))
        val id = assertNotNull(a.playlists.createSetCopy("Порядок", list))
        fun exchange() = runBlocking { a.sync(server); b.sync(server); a.sync(server) }
        exchange()
        assertTrue(a.playlists.saveVersion(assertNotNull(a.playlists.playlist(id))))
        val saved = a.playlists.versions(id).first()
        val base = PlaylistOrder.itemId(id, repeated.ref)
        assertEquals(listOf(base, "${base}_r2"), saved.ids.take(2))
        a.playlists.removeAt(listOf(PlaylistSpot(0, repeated)), id)
        exchange()
        assertEquals(JsonNull, server.value("playlist_item", base))
        val review = assertNotNull(a.playlists.reviewVersion(id, saved))
        assertEquals("${base}_r2", review.currentIds.first())
        val rows = review.rows()
        assertEquals(VersionReview.Change.Added, rows[0].change)
        assertEquals(VersionReview.Change.Same, rows[1].change)
        assertEquals(0, rows[1].from)
        assertFalse(rows.last().track.available)
        assertTrue(a.playlists.restoreVersion(review))
        exchange()
        assertEquals(list, b.playlists.playlist(id)?.tracks)
        assertTrue(server.value("playlist_item", base) != JsonNull)
        assertEquals(0, a.engine.scan())
        assertEquals(0, b.engine.scan())
    }

    @Test
    fun aNewOccurrenceDoesNotBorrowTheIdRetainedByAnOlderVersion() {
        val a = StoreDevice("a")
        val track = testTrack(8)
        val id = assertNotNull(a.playlists.createSetCopy("Повторы", listOf(track, track, track)))
        assertTrue(a.playlists.saveVersion(assertNotNull(a.playlists.playlist(id))))
        val saved = a.playlists.versions(id).single()
        a.playlists.removeAt(listOf(PlaylistSpot(1, track)), id)
        a.playlists.restore(listOf(PlaylistSpot(2, track.copy(title = "Ещё одна"))), id)
        val review = assertNotNull(a.playlists.reviewVersion(id, saved))
        val base = PlaylistOrder.itemId(id, track.ref)
        assertEquals(listOf(base, "${base}_r3", "${base}_r4"), review.currentIds)
        assertEquals(1, review.rows().count { it.change == VersionReview.Change.Added })
        assertEquals(1, review.rows().count { it.change == VersionReview.Change.Removed })
        a.playlists.removeAt(listOf(PlaylistSpot(0, track)), id)
        a.playlists.restore(listOf(PlaylistSpot(2, track.copy(title = "Пятая"))), id)
        val later = assertNotNull(a.playlists.reviewVersion(id, saved))
        assertEquals(listOf("${base}_r3", "${base}_r4", "${base}_r5"), later.currentIds)
    }

    @Test
    fun simultaneousEditsKeepTheLocalRowAndOfferTheRemoteOrderWithoutPublishingIt() {
        val server = MemorySyncServer()
        val a = StoreDevice("local")
        val songs = listOf(testTrack(1), testTrack(2), testTrack(1))
        val id = assertNotNull(a.playlists.createSetCopy("Локальный", songs))
        runBlocking { a.sync(server) }
        a.tick()
        a.playlists.removeAt(listOf(PlaylistSpot(2, songs.last())), id)
        a.engine.scan()
        val incomingId = PlaylistOrder.itemId(id, "sc:1") + "_r2"
        val remote = SonarJson.parseToJsonElement(
            """{"playlist_id":"$id","ref":"sc:1","position":-1,"added_at":1,"track":{"ref":"sc:1","title":"Концерт","artist":"A1"}}""",
        )
        val count = a.engine.pendingCount
        a.engine.apply(listOf(SyncChange("playlist_item", incomingId, remote, 72)))
        assertEquals(count, a.engine.pendingCount)
        assertEquals(songs.take(2), a.playlists.playlist(id)?.tracks)
        val conflict = a.playlists.versions(id).single { it.kind == VersionKind.Conflict }
        assertEquals(incomingId, conflict.ids.first())
        assertEquals("Концерт", conflict.tracks.first().title)
        val review = assertNotNull(a.playlists.reviewVersion(id, conflict))
        assertTrue(a.playlists.restoreVersion(review))
        assertEquals(conflict.tracks, a.playlists.playlist(id)?.tracks)
        val backup = a.playlists.versions(id).single { it.kind == VersionKind.BeforeRestore }
        assertTrue(a.playlists.restoreVersion(assertNotNull(a.playlists.reviewVersion(id, backup))))
        assertEquals(songs.take(2), a.playlists.playlist(id)?.tracks)
    }

    @Test
    fun failureBeforeRenameDoesNotPublishChangesOrOverwriteTheSavedFile() {
        val dir = Files.createTempDirectory("playlist-versions").toFile()
        val file = File(dir, "db.json")
        fun open() = PlaylistStore(file, writer = Executor { it.run() })
        try {
            val store = open()
            val id = assertNotNull(store.create("Первая", listOf(testTrack(1))))
            assertTrue(store.saveVersion(assertNotNull(store.playlist(id))))
            store.rename(id, "Вторая")
            val previous = store.versions(id).single()
            val review = assertNotNull(store.reviewVersion(id, previous))
            val before = file.readText()
            val obstacle = File(dir, "db.json.tmp")
            assertTrue(obstacle.mkdir())
            assertFalse(store.restoreVersion(review))
            assertEquals(before, file.readText())
            assertEquals("Вторая", store.playlist(id)?.name)
            assertTrue(obstacle.delete())
            assertTrue(store.restoreVersion(review))
            val restarted = open()
            assertEquals("Первая", restarted.playlist(id)?.name)
            val backup = restarted.versions(id).single { it.kind == VersionKind.BeforeRestore }
            assertEquals("Вторая", backup.name)
            val undo = assertNotNull(restarted.reviewVersion(id, backup))
            restarted.importProfile = { "other-owner" }
            assertTrue(restarted.versions(id).isEmpty())
            assertFalse(restarted.restoreVersion(undo))
            assertNull(restarted.reviewVersion(id, backup))
            restarted.importProfile = { null }
            restarted.rename(id, "Третья")
            assertFalse(restarted.restoreVersion(undo))
            assertEquals("Третья", restarted.playlist(id)?.name)
        } finally {
            dir.deleteRecursively()
        }
    }
}
