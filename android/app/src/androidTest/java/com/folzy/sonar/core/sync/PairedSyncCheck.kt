package com.folzy.sonar.core.sync

import android.app.Instrumentation
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** SVC-01. Только одноразовый профиль тестового AVD, без сетевых разрешений и учётных данных. */
private class PairTransport(private val folder: File) : SyncTransport {
    private var seq = 0

    suspend fun exchange(request: String): String {
        val key = "android-${++seq}"
        val tmp = File(folder, "$key.tmp")
        tmp.writeText(request)
        check(tmp.renameTo(File(folder, "$key.request")))
        val reply = File(folder, "$key.reply")
        while (!reply.exists()) delay(75)
        return reply.readText()
    }

    override suspend fun push(ops: List<SyncOp>): SyncPushReply =
        SonarJson.decodeFromString(exchange(SonarJson.encodeToString(SyncPushBody(ops))))

    override suspend fun pull(since: Long): SyncPullReply {
        val changes = mutableListOf<SyncChange>()
        var cursor = since
        repeat(32) {
            val page = SonarJson.decodeFromString<SyncPullPage>(exchange("""{"since":$cursor}"""))
            changes.addAll(page.changes)
            cursor = page.rev
            if (page.more != true) return SyncPullReply(cursor, changes)
        }
        error("Не завершилась выдача")
    }

    override suspend fun plays(plays: List<PlayUpload>): Int = error("Лишний запрос")
}

private class PairDevice(dir: File) {
    var clock = 1_800_000_010_000L
    val store = PlaylistStore(File(dir, "playlists.json"), now = { clock }, writer = Executor { it.run() })
    val engine = SyncEngine(
        deviceId = "android-pair",
        adapters = listOf(PlaylistSyncAdapter(store) { clock }),
        file = File(dir, "sync.json"),
        blobDir = File(dir, "blobs"),
        now = { clock },
        retryPauseMs = 0,
    )
}

internal suspend fun Instrumentation.checkPairedSync(): String {
    check(android.os.Build.MODEL.contains("sdk", ignoreCase = true))
    val dir = File(targetContext.cacheDir, "sonar-pair")
    check(dir.mkdir()) { "Нужна новая папка прогона" }
    try {
        val transport = PairTransport(dir)
        val initial = PairDevice(dir)
        try {
            initial.engine.syncOnce(transport)
            error("Ожидался обрыв второй страницы")
        } catch (_: SerializationException) {
            check(initial.engine.journal.pulledRev == 0L)
            check(initial.store.playlists.value.isEmpty())
        }
        val second = PairDevice(dir)
        second.engine.syncOnce(transport)
        val list = second.store.playlists.value.single()
        check(list.tracks.map { it.ref } == listOf("sc:1", "sc:2", "sc:1", "sc:3"))
        second.clock += 50L
        check(second.store.removeAt(listOf(PlaylistSpot(0, list.tracks.first())), list.id).size == 1)
        val restarted = PairDevice(dir)
        restarted.clock += 100L
        restarted.engine.syncOnce(transport)
        val first = PlaylistOrder.itemId(list.id, "sc:1")
        check(restarted.engine.journal.value("playlist_item", first) == JsonNull)
        check(restarted.engine.journal.value("playlist_item", "${first}_r2") is JsonObject)
        val final = PairDevice(dir)
        val report = final.engine.syncOnce(transport)
        check(report.pushed == 0 && report.pulled == 0)
        check(final.store.playlists.value.single().tracks.map { it.ref } == listOf("sc:2", "sc:1", "sc:3"))
        transport.exchange("""{"revision":${final.engine.journal.pulledRev}}""")
        return "SVC-01"
    } finally {
        dir.deleteRecursively()
    }
}
