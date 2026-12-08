package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.SonarJson
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Транспорты-заглушки и мелочи для тестов движка (общие у SyncEngineTest, SyncBlobEngineTest, SyncMassDeleteEngineTest).

fun tempDir(): File = Files.createTempDirectory("sonar-sync").toFile().also { it.deleteOnExit() }

/** Размер тела `POST /sync/push` в байтах (ASCII в тестах — символы = байты). */
fun pushBodySize(ops: List<SyncOp>, allowMassDelete: Boolean? = null): Int =
    SonarJson.encodeToString(SyncPushBody.serializer(), SyncPushBody(ops, allowMassDelete)).toByteArray(Charsets.UTF_8).size

/** Принимает push как есть и запоминает размеры тел. */
class RecordingTransport : StubTransport() {
    val bodies = mutableListOf<Int>()
    var ops = 0

    override suspend fun push(ops: List<SyncOp>, allowMassDelete: Boolean): SyncPushReply {
        bodies += pushBodySize(ops)
        this.ops += ops.size
        return super.push(ops, allowMassDelete)
    }
}

/** Сеть недоступна: всё падает. */
class DownTransport : StubTransport() {
    override suspend fun push(ops: List<SyncOp>, allowMassDelete: Boolean): SyncPushReply = throw java.io.IOException("нет сети")

    override suspend fun pull(since: Long): SyncPullReply = throw java.io.IOException("нет сети")
}

/** Сервер «принял» push, но ни одной операции не подтвердил. */
class PartialTransport : StubTransport() {
    override suspend fun push(ops: List<SyncOp>, allowMassDelete: Boolean): SyncPushReply = SyncPushReply(emptyList())
}

/** Страницы снимка отдаёт функция; `afters` — какие курсоры просили. */
class PagedSnapshotTransport(private val page: (Long) -> SnapshotPage) : StubTransport() {
    val afters = mutableListOf<Long>()

    override suspend fun snapshotPage(after: Long): SnapshotPage {
        afters += after
        return page(after)
    }
}

/** Тела по sha; `fail` может бросить до выдачи; `ranges` — как просили («-» — без `Range`). */
class BlobTransport(val blobs: MutableMap<String, ByteArray> = HashMap()) : StubTransport() {
    val ranges = mutableListOf<String>()
    var fail: (sha: String, range: IntRange?) -> Unit = { _, _ -> }
    var pulled: List<SyncChange> = emptyList()

    override suspend fun pull(since: Long): SyncPullReply =
        SyncPullReply(pulled.maxOfOrNull { it.rev } ?: 0, pulled)

    override suspend fun blobPart(sha: String, range: IntRange?): ByteArray {
        ranges += range?.let { "bytes=${it.first}-${it.last}" } ?: "-"
        fail(sha, range)
        val data = blobs[sha] ?: throw ApiError(404, "not_found", "нет")
        return range?.let { data.copyOfRange(it.first, minOf(it.last + 1, data.size)) } ?: data
    }
}

/** Заглушка `{"$blob": sha, "bytes": N}` для строки настройки. */
fun blobStub(sha: String, bytes: Int, rev: Long, key: String = "profile.avatar"): SyncChange =
    SyncChange("setting", key, buildJsonObject {
        put("\$blob", sha)
        put("bytes", bytes)
    }, rev)

/** Тело `value_json` для строки из `n` символов и его sha256. */
fun blobBody(n: Int): Pair<ByteArray, String> {
    val data = SonarJson.encodeToString(JsonElement.serializer(), JsonPrimitive("a".repeat(n))).toByteArray(Charsets.UTF_8)
    return data to sha256Hex(data)
}
