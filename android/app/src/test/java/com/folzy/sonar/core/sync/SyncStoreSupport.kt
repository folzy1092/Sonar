package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.LibraryPersistence
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.Loaded
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.Rows
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers

// Общее для тестов адаптеров хранилищ и службы синка: настоящие `LibraryStore` и `PlaylistStore` (в памяти / во временной папке),
// поверх них — адаптеры и движок, как их собирает `SonarApp.makeSyncEngine`.

class MemoryLibrary : LibraryPersistence {
    var stored: Loaded? = Loaded(Rows())

    override fun load(): Loaded? = stored

    override fun save(rows: Rows): Boolean {
        stored = Loaded(rows)
        return true
    }
}

fun testTrack(id: Int, artist: String = "A$id") = Track(ref = "sc:$id", title = "T$id", artist = artist, durationMs = 60_000)

/** «Телефон» для тестов: хранилища, часы и движок с четырьмя адаптерами Android. */
class StoreDevice(private val id: String, private val dir: File = tempDir(), start: Long = 1_800_000_000_000L) {
    var clock = start
    val library = LibraryStore(MemoryLibrary(), writeDispatcher = Dispatchers.Unconfined, clock = { clock })
    val playlists = PlaylistStore(File(dir, "playlists.json"), now = { clock }, writer = Executor { it.run() })
    val engine = makeEngine(id, dir)

    /** Новый движок на тех же хранилищах и том же `sync.json` — как после выхода из аккаунта и нового входа. */
    fun freshEngine(): SyncEngine = makeEngine(id, dir)

    private fun makeEngine(id: String, dir: File) = SyncEngine(
        deviceId = id,
        adapters = listOf(
            LikesSyncAdapter(library, playlists) { clock },
            DislikesSyncAdapter(library, { ref -> library.liked.value.firstOrNull { it.ref == ref }?.artist }) { clock },
            TrackPrefsSyncAdapter(library),
            PlaylistSyncAdapter(playlists) { clock },
        ),
        file = File(dir, "sync.json"),
        blobDir = File(dir, "blobs"),
        now = { clock },
        retryPauseMs = 0,
    )

    fun tick(ms: Long = 10) {
        clock += ms
    }

    fun likedRefs(): List<String> = library.liked.value.map { it.ref }

    /** Свою правку — в журнал, потом обмен с [server]. */
    suspend fun sync(server: SyncTransport): SyncReport {
        tick()
        return engine.syncOnce(server)
    }
}
