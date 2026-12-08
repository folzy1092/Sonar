package com.folzy.sonar.core.sync

import java.io.File
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Общее для тестов синка: хранилище-заглушка, сервер в памяти (порт `actor MemorySyncServer` из
// `ios/Sonar/Core/Sync/SyncEngine.swift` и `MemoryServer` Windows `sync.rs`), устройство и транспорты-заглушки.

fun jsonOf(n: Int): JsonElement = buildJsonObject { put("n", n) }

fun str(text: String): JsonElement = JsonPrimitive(text)

/** Хранилище-заглушка одного типа: значения в словаре. Каким его видит движок — настраивается. */
class MapAdapter(private val type: String = "setting") : SyncAdapter {
    override val types: Set<String> = setOf(type)
    val values = LinkedHashMap<String, JsonElement>()

    /** Сколько раз звали `applyBatch` и по скольку строк. */
    val batches = mutableListOf<Int>()
    var scannable = true
    var accepts: (SyncChange) -> Boolean = { true }
    var expired: (SyncKey, JsonElement) -> Boolean = { _, _ -> false }
    var finish: () -> Set<SyncKey> = { emptySet() }
    var snapshots = 0

    override val canScan: Boolean get() = scannable

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> {
        snapshots++
        return values.mapKeys { SyncKey(type, it.key) }
    }

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        if (!accepts(change)) return false
        if (change.value is JsonNull) values.remove(change.key) else values[change.key] = change.value
        return true
    }

    override fun applyBatch(changes: List<SyncChange>, journal: SyncJournalView): Int {
        batches += changes.size
        return changes.count { apply(it, journal) }
    }

    override fun finishApply(journal: SyncJournalView): Set<SyncKey> = finish()

    override fun isExpired(key: SyncKey, value: JsonElement): Boolean = expired(key, value)

    fun fill(range: IntRange, make: (Int) -> JsonElement = ::jsonOf) {
        range.forEach { values["k$it"] = make(it) }
    }

    fun keep(range: IntRange) {
        val keep = range.map { "k$it" }.toSet()
        values.keys.retainAll(keep)
    }
}

/** Сервер в памяти: глобальный rev, повтор `op_id` не применяется дважды (но подтверждается), настройки — «побеждает позднее» по `client_ts`. */
class MemorySyncServer : SyncTransport {
    private data class Row(val value: JsonElement, val rev: Long, val ts: Long)

    private val lock = Any()
    private var rev = 0L
    private val rows = HashMap<SyncKey, Row>()
    private val seen = HashSet<String>()
    var playsCount = 0
        private set
    var pushCalls = 0
        private set

    override suspend fun push(ops: List<SyncOp>): SyncPushReply = synchronized(lock) {
        pushCalls++
        val applied = mutableListOf<String>()
        for (op in ops) {
            if (seen.add(op.opId)) {
                val key = SyncKey(op.type, op.key)
                val older = op.type == "setting" && (rows[key]?.let { it.ts > op.clientTs } ?: false)
                rev += 1
                if (older) {
                    // проигравшее изменение: победитель уходит в pull заново, чтобы отправивший его получил
                    rows[key] = rows.getValue(key).copy(rev = rev)
                } else {
                    rows[key] = Row(op.value, rev, op.clientTs)
                }
            }
            applied += op.opId
        }
        SyncPushReply(applied)
    }

    override suspend fun pull(since: Long): SyncPullReply = synchronized(lock) {
        val changes = rows.filter { it.value.rev > since }
            .map { SyncChange(it.key.type, it.key.key, it.value.value, it.value.rev) }
            .sortedBy { it.rev }
        SyncPullReply(rev, changes)
    }

    override suspend fun plays(plays: List<PlayUpload>): Int = synchronized(lock) {
        playsCount += plays.size
        plays.size
    }

    override suspend fun snapshot(): SyncPullReply = synchronized(lock) {
        val changes = rows.filter { it.value.value !is JsonNull }
            .map { SyncChange(it.key.type, it.key.key, it.value.value, it.value.rev) }
            .sortedBy { it.rev }
        SyncPullReply(rev, changes)
    }

    fun value(type: String, key: String): JsonElement? = synchronized(lock) { rows[SyncKey(type, key)]?.value }
}

/** Транспорт «всё принял, ничего нет»; тесты подменяют нужное. */
open class StubTransport : SyncTransport {
    val pushFlags = mutableListOf<Boolean>()
    var deletions = 0
    val playRefs = mutableListOf<String>()

    override suspend fun push(ops: List<SyncOp>): SyncPushReply = push(ops, allowMassDelete = false)

    override suspend fun push(ops: List<SyncOp>, allowMassDelete: Boolean): SyncPushReply {
        pushFlags += allowMassDelete
        deletions += ops.count { it.value is JsonNull }
        return SyncPushReply(ops.map { it.opId })
    }

    override suspend fun pull(since: Long): SyncPullReply = SyncPullReply(0, emptyList())

    override suspend fun plays(plays: List<PlayUpload>): Int {
        playRefs += plays.map { it.ref }
        return plays.size
    }

    override suspend fun snapshot(): SyncPullReply = SyncPullReply(0, emptyList())
}

/** Устройство для тестов: свои хранилища-заглушки в temp, часы и движок поверх. */
class SyncDevice(
    id: String,
    val dir: File,
    val settings: MapAdapter = MapAdapter("setting"),
    val likes: MapAdapter = MapAdapter("like"),
    plays: ((Long) -> List<PlayUpload>)? = null,
) {
    var clock = 1_800_000_000_000L
    val engine = SyncEngine(
        deviceId = id,
        adapters = listOf(settings, likes),
        file = File(dir, "sync.json"),
        blobDir = File(dir, "blobs"),
        plays = plays,
        now = { clock },
        retryPauseMs = 0,
    )

    fun tick(ms: Long = 10) {
        clock += ms
    }

    suspend fun sync(transport: SyncTransport): SyncReport = engine.syncOnce(transport)
}
