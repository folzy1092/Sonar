package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

// Журнал синка на телефоне — порт `ios/Sonar/Core/Sync/SyncJournal.swift` (на ПК каждая строка SQLite сама несёт `rev`:
// `windows/src-tauri/src/store/sync.rs`). **Правила журнала (rev, pushedRev, «чужие» строки, защита от массового удаления,
// смена стороны) менять во всех местах: iOS (ios/Sonar/Core/Sync), Windows (windows/src-tauri/src/store/sync.rs,
// sync.rs), Android.** Защита от массового удаления — ещё и `server/sonar/sync.py` `MASS_DELETE_*`.
//
// Данные на Android лежат в хранилищах (медиатека, плейлисты, настройки), поэтому журнал держит рядом последнее известное
// значение каждой строки и её `rev`. `reconcile` сравнивает снимок хранилищ с журналом: новое или изменённое получает
// свежий `rev` (как `next_rev()` на ПК), пропавшее — tombstone `JsonNull`. «Не отправлено» = `rev > pushedRev`.
// Пришедшее с сервера пишется с `rev = 0` — обратно не поедет. Строки, которые телефон хранить не умеет, лежат здесь же с
// `foreign = true`: не теряются и не превращаются в удаление.
//
// Класс не потокобезопасен: движок (`SyncEngine`) держит его под своим замком. Файл — та же JSON-форма, что у iOS
// (`rows` списком `{t, k, row}`, `blobs` списком `{t, k, ref}`), поля — по именам Swift `Codable`.

/** Что адаптерам хранилищ можно знать о журнале: только чтение. Живёт на время вызова — не хранить. */
interface SyncJournalView {
    val rows: Map<SyncKey, SyncJournal.Row>

    /** Глобальный локальный счётчик (`sync_rev` на ПК). */
    val rev: Long

    /** Всё до этого rev отправлено. */
    val pushedRev: Long

    /** До какого серверного rev уже получено (`GET /sync/pull?since=`). */
    val pulledRev: Long

    /** Прослушивания до этого момента (мс) уже ушли в `POST /plays`. */
    val playsUploadedAt: Long

    /** С кем идёт обмен (`server`, ПК по Wi‑Fi…). `null` — журнал до смены стороны, был только сервер. */
    val target: String?

    /** Картинки профиля, которые сервер прислал заглушкой `{"$blob"…}`: ждут докачки. */
    val blobs: Map<SyncKey, SyncJournal.BlobRef>

    val pendingCount: Int

    fun value(key: SyncKey): JsonElement?

    fun value(type: String, key: String): JsonElement? = value(SyncKey(type, key))

    /** Есть ли у строки своё неотправленное изменение. */
    fun isPending(key: SyncKey): Boolean
}

class SyncJournal : SyncJournalView {
    @Serializable
    data class Row(
        val value: JsonElement = JsonNull,
        val rev: Long,
        val ts: Long,
        val foreign: Boolean = false,
    )

    /** Заглушка крупного значения: sha256 тела `value_json`, его длина и серверный rev строки. */
    @Serializable
    data class BlobRef(val sha: String, val bytes: Int, val rev: Long)

    /** Итог `reconcile`: сколько строк изменилось, по каким типам удаления пропущены (тип → сколько строк пропало) и какие строки остались живыми из-за защиты. */
    data class RecordResult(
        val changed: Int = 0,
        val skipped: Map<String, Int> = emptyMap(),
        val blocked: List<SyncKey> = emptyList(),
    )

    private val rowMap = HashMap<SyncKey, Row>()
    private val blobMap = HashMap<SyncKey, BlobRef>()

    override val rows: Map<SyncKey, Row> get() = rowMap
    override var rev: Long = 0
        private set
    override var pushedRev: Long = 0
        private set
    override var pulledRev: Long = 0
    override var playsUploadedAt: Long = 0
    override var target: String? = null
        private set
    override val blobs: Map<SyncKey, BlobRef> get() = blobMap

    override val pendingCount: Int get() = rowMap.values.count { it.rev > pushedRev }

    override fun value(key: SyncKey): JsonElement? = rowMap[key]?.value

    override fun isPending(key: SyncKey): Boolean = (rowMap[key]?.rev ?: 0) > pushedRev

    /** Вернуть курсор отправки назад (`takeAll` оборвался — своё неотправленное не забываем). */
    fun restorePushed(upto: Long) {
        pushedRev = upto
    }

    fun setBlob(key: SyncKey, ref: BlobRef) {
        blobMap[key] = ref
    }

    fun clearBlob(key: SyncKey) {
        blobMap.remove(key)
    }

    /**
     * Сменить сторону обмена. Новая не видела ни нашего `pushedRev`, ни своего `rev` — отправляем всё заново и забираем всё её
     * (повтор безопасен). Строки с `rev = 0` — пришедшие и наше же эхо от прежней стороны — получают свежий `rev`, иначе сброс
     * `pushedRev` их не поднимет (как `Store::sync_target` на ПК). Прослушивания не трогаем. Вернёт, сменилась ли сторона.
     */
    fun use(tag: String): Boolean {
        if ((target ?: DEFAULT_TARGET) == tag) {
            target = tag
            return false
        }
        target = tag
        for (key in rowMap.keys.sorted()) {
            val row = rowMap[key] ?: continue
            if (row.rev != 0L) continue
            rev += 1
            rowMap[key] = row.copy(rev = rev)
        }
        pushedRev = 0
        pulledRev = 0
        blobMap.clear() // новая сторона пришлёт свои заглушки заново
        return true
    }

    // --- свои изменения

    /** Сверить снимок хранилищ с журналом для типов `types`; вернёт, сколько строк изменилось. */
    fun record(snapshot: Map<SyncKey, JsonElement>, types: Set<String>, now: Long, allowMassDelete: Boolean = false): Int =
        reconcile(snapshot, types, now, allowMassDelete).changed

    /**
     * То же, что `record`, но ещё говорит, у каких типов удаления не записаны из-за защиты от массового удаления: если из
     * хранилища разом пропало больше [MASS_DELETE_MIN] лайков и больше [MASS_DELETE_SHARE] от живых, это не похоже на выбор
     * человека (скорее хранилище загрузилось пустым или неполным). Защита — только у `like`, как на сервере.
     * `allowMassDelete` — человек явно сказал «правда — телефон»: защита не действует.
     */
    fun reconcile(
        snapshot: Map<SyncKey, JsonElement>,
        types: Set<String>,
        now: Long,
        allowMassDelete: Boolean = false,
    ): RecordResult {
        var changed = 0
        for ((key, value) in snapshot.entries.sortedBy { it.key }) {
            if (key.type !in types) continue
            val row = rowMap[key]
            if (row != null && row.value == value) {
                // своё совпало с пришедшим — теперь строка наша, отправлять нечего
                if (row.foreign) rowMap[key] = row.copy(foreign = false)
                continue
            }
            rev += 1
            rowMap[key] = Row(value, rev, now)
            changed += 1
        }
        // по защищённым типам отдельно: сколько своих живых строк и сколько из них пропало в снимке
        val live = HashMap<String, Int>()
        val gone = HashMap<String, Int>()
        for ((key, row) in rowMap) {
            if (key.type !in types || key.type !in MASS_DELETE_TYPES || row.foreign || row.value is JsonNull) continue
            live[key.type] = (live[key.type] ?: 0) + 1
            if (key !in snapshot) gone[key.type] = (gone[key.type] ?: 0) + 1
        }
        val skipped = HashMap<String, Int>()
        if (!allowMassDelete) {
            for ((type, count) in gone) {
                if (count > MASS_DELETE_MIN && count.toDouble() > MASS_DELETE_SHARE * (live[type] ?: 0)) skipped[type] = count
            }
        }
        val blocked = ArrayList<SyncKey>()
        for ((key, row) in rowMap.entries.sortedBy { it.key }.map { it.key to it.value }) {
            if (key.type !in types || row.foreign || row.value is JsonNull || key in snapshot) continue
            if (key.type in skipped) {
                blocked += key
                continue
            }
            rev += 1
            rowMap[key] = Row(JsonNull, rev, now)
            changed += 1
        }
        return RecordResult(changed, skipped, blocked)
    }

    /** Неотправленное, не больше `limit` операций, по возрастанию rev. */
    fun pendingOps(deviceId: String, limit: Int): PushPlan {
        var ops = rowMap.mapNotNull { (key, row) ->
            if (row.rev <= pushedRev) null
            else SyncOp("$deviceId:${key.type}:${key.key}:${row.rev}", key.type, key.key, row.value, row.ts, row.rev)
        }.sortedBy { it.rev }
        var upto = ops.lastOrNull()?.rev ?: maxOf(pushedRev, rev)
        val cap = limit.coerceAtLeast(0)
        if (ops.size > cap) {
            upto = ops[cap].rev - 1
            ops = ops.take(cap)
        }
        return PushPlan(ops, upto)
    }

    /** Убрать строки типов `types`, которые больше не держим (`SyncAdapter.isExpired`), — без tombstone. Вернёт, сколько убрано. */
    fun drop(types: Set<String>, expired: (SyncKey, JsonElement) -> Boolean): Int {
        val gone = rowMap.filter { (key, row) -> key.type in types && expired(key, row.value) }.keys.toList()
        gone.forEach { rowMap.remove(it) }
        return gone.size
    }

    /**
     * «Отправить»: всё своё (типов `types`, не «чужое», не удалённое) — заново со свежим `rev` и `ts`, плюс удаления для
     * `deleting`. Следующая отправка унесёт это новыми `op_id`.
     */
    fun republish(types: Set<String>, deleting: List<SyncKey>, now: Long) {
        for (key in rowMap.keys.sorted()) {
            val row = rowMap[key] ?: continue
            if (key.type !in types || row.foreign || row.value is JsonNull) continue
            rev += 1
            rowMap[key] = Row(row.value, rev, now)
        }
        for (key in deleting.sorted()) {
            rev += 1
            rowMap[key] = Row(JsonNull, rev, now)
        }
    }

    /** Сервер принял отправку — всё до `upto` отправлено. */
    fun markPushed(upto: Long) {
        if (upto > pushedRev) pushedRev = upto
    }

    // --- пришедшее

    /** Записать пришедшее с сервера (`rev = 0` — уже на сервере). */
    fun store(key: SyncKey, value: JsonElement, foreign: Boolean, now: Long) {
        rowMap[key] = Row(value, 0, now, foreign)
    }

    /** Хранилище приняло пришедшую строку позже (`SyncAdapter.finishApply`): она больше не «чужая». */
    fun adopt(key: SyncKey) {
        val row = rowMap[key] ?: return
        rowMap[key] = row.copy(foreign = false)
    }

    /** После применения: значение, каким его теперь видит хранилище (чтобы `scan` не принял его за своё). */
    fun settle(key: SyncKey, value: JsonElement?) {
        val row = rowMap[key] ?: return
        if (row.rev > pushedRev) return
        rowMap[key] = row.copy(value = value ?: JsonNull)
    }

    /** Выход из аккаунта: другой аккаунт начнёт с чистого слияния. Данные на телефоне не трогаются. */
    fun reset() {
        rowMap.clear()
        blobMap.clear()
        rev = 0
        pushedRev = 0
        pulledRev = 0
        playsUploadedAt = 0
        target = null
    }

    fun copy(): SyncJournal {
        val other = SyncJournal()
        other.rowMap.putAll(rowMap)
        other.blobMap.putAll(blobMap)
        other.rev = rev
        other.pushedRev = pushedRev
        other.pulledRev = pulledRev
        other.playsUploadedAt = playsUploadedAt
        other.target = target
        return other
    }

    // --- файл

    fun encode(): String {
        val stored = StoredJournal(
            rows = rowMap.entries.sortedBy { it.key }.map { StoredRow(it.key.type, it.key.key, it.value) },
            rev = rev,
            pushedRev = pushedRev,
            pulledRev = pulledRev,
            playsUploadedAt = playsUploadedAt,
            target = target,
            blobs = blobMap.entries.sortedBy { it.key }.map { StoredBlob(it.key.type, it.key.key, it.value) }.ifEmpty { null },
        )
        return SonarJson.encodeToString(StoredJournal.serializer(), stored)
    }

    companion object {
        /** Защита от массового удаления — как на сервере `sync.MASS_DELETE_*`; **менять в обоих местах** (и на iOS, и на ПК). */
        const val MASS_DELETE_MIN = 50
        const val MASS_DELETE_SHARE = 0.2
        val MASS_DELETE_TYPES: Set<String> = setOf("like")

        /** Сторона обмена журнала без метки — сервер. */
        const val DEFAULT_TARGET = "server"

        /** Журнал из текста файла; битый или чужой — `null` (вызывающий начинает с пустого, как на iPhone). */
        fun decode(text: String): SyncJournal? {
            val stored = try {
                SonarJson.decodeFromString(StoredJournal.serializer(), text)
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            val journal = SyncJournal()
            // при повторе ключа побеждает последний, как `uniquingKeysWith` на iPhone
            stored.rows.forEach { journal.rowMap[SyncKey(it.t, it.k)] = it.row }
            stored.blobs.orEmpty().forEach { journal.blobMap[SyncKey(it.t, it.k)] = it.ref }
            journal.rev = stored.rev
            journal.pushedRev = stored.pushedRev
            journal.pulledRev = stored.pulledRev
            journal.playsUploadedAt = stored.playsUploadedAt
            journal.target = stored.target
            return journal
        }
    }
}

// Словарь с ключом-структурой — списком строк, как у iPhone.
@Serializable
private class StoredRow(val t: String, val k: String, val row: SyncJournal.Row)

@Serializable
private class StoredBlob(val t: String, val k: String, val ref: SyncJournal.BlobRef)

@Serializable
private class StoredJournal(
    val rows: List<StoredRow> = emptyList(),
    val rev: Long = 0,
    val pushedRev: Long = 0,
    val pulledRev: Long = 0,
    val playsUploadedAt: Long = 0,
    val target: String? = null,
    val blobs: List<StoredBlob>? = null,
)
