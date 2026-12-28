package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.VersionKind
import com.folzy.sonar.core.storage.PlaylistHistory
import com.folzy.sonar.core.storage.PlaylistVersion
import com.folzy.sonar.core.storage.entryIds
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.encodeToJsonElement
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

class PlaylistVersionTest {
    @Test
    fun simultaneousEditsKeepTheLocalRowAndSaveTheRemoteOrderWithoutPublishingIt() {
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
    }

    @Test
    fun syncPreservesLegacySnapshotsAndSavesTheLocalOrderAcrossRestarts() {
        val dir = Files.createTempDirectory("playlist-versions").toFile()
        val file = File(dir, "db.json")
        fun open() = PlaylistStore(file, writer = Executor { it.run() })
        try {
            val store = open()
            val tracks = listOf(testTrack(1), testTrack(1), testTrack(2).copy(available = false))
            val id = assertNotNull(store.createSetCopy("До", tracks))
            val before = assertNotNull(store.playlist(id))
            val ids = before.entryIds()
            val manual = PlaylistVersion(VersionKind.Manual, 1L, "Старая", tracks, ids)
            val backup = manual.copy(kind = VersionKind.BeforeRestore, name = "Копия")
            val previous = SonarJson.parseToJsonElement(file.readText()).jsonObject
            val history = PlaylistHistory(null, ids, versions = listOf(manual, backup))
            val migrated = JsonObject(previous + ("history" to JsonObject(mapOf(id to SonarJson.encodeToJsonElement(history)))))
            file.writeText(migrated.toString())
            open().applySynced(listOf(before.copy(name = "После", tracks = tracks.reversed())),
                entryIds = mapOf(id to ids.reversed()))
            val restarted = open()
            assertEquals("После", restarted.playlist(id)?.name)
            val snapshots = restarted.versions(id)
            assertEquals(listOf(manual, backup), snapshots.drop(1))
            val auto = snapshots.first()
            assertEquals(VersionKind.BeforeSync, auto.kind)
            assertTrue(auto.matches(before, ids))
            restarted.importProfile = { "other-owner" }
            assertTrue(restarted.versions(id).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
