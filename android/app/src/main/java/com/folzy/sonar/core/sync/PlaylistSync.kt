package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.array
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.isNull
import com.folzy.sonar.core.model.number
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.storage.PlaylistMath
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistVersion
import com.folzy.sonar.core.storage.VersionKind
import com.folzy.sonar.core.storage.SonarPlaylist
import kotlin.math.abs
import kotlin.math.nextUp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Свои плейлисты Sonar в синке (API.md §6) — порт `ios/Sonar/Core/Sync/PlaylistSync.swift`: `playlist` `pl_…` {name, hidden,
// source_ref, created_at, updated_at, owner, collaborators} и `playlist_item` <id элемента> {playlist_id, ref, position, added_at,
// track}. На ПК это строки SQLite с дробной `position`; на телефоне — `PlaylistStore` со списком треков, без id элементов. Id и
// позиции телефон берёт из журнала синка (что пришло или ушло раньше), новым — придумывает: id из плейлиста и ref, позицию
// между соседями. **Менять во всех местах: iOS, Windows (`store/sync.rs`), Android.**

/**
 * Порядок элементов через дробную `position`, как на ПК (`add_to_playlist`, `reorder_playlist`): известные позиции по
 * возможности не меняются — остаётся самая длинная возрастающая цепочка, остальные встают между её звеньями. Тогда перенос
 * одного трека на телефоне — одна строка в синке, а не весь плейлист.
 */
object PlaylistOrder {
    private const val EXACT_DOUBLE = 9e15
    private const val FNV_OFFSET = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
    private const val FNV_PRIME = 0x100000001b3L

    /** Позиции для списка, где `known[i]` — прошлая позиция i-го трека (null — новый). Строго возрастают. */
    fun positions(known: List<Double?>): List<Double> {
        val n = known.size
        if (n == 0) return emptyList()
        val anchors = longestIncreasing(known)
        val out = DoubleArray(n)
        for (i in anchors) out[i] = known[i] ?: 0.0
        val bounds: List<Int?> = listOf<Int?>(null) + anchors + listOf<Int?>(null)
        for (b in 0 until bounds.size - 1) {
            val lower = bounds[b]
            val upper = bounds[b + 1]
            val start = (lower ?: -1) + 1
            val end = upper ?: n
            if (start >= end) continue
            when {
                lower != null && upper != null -> {
                    val lo = out[lower]
                    val hi = out[upper]
                    val span = (upper - lower).toDouble()
                    for (i in start until end) out[i] = lo + (hi - lo) * (i - lower).toDouble() / span
                }
                upper != null -> for (i in start until end) out[i] = out[upper] - (upper - i).toDouble()
                lower != null -> for (i in start until end) out[i] = out[lower] + (i - lower).toDouble()
                else -> for (i in start until end) out[i] = i.toDouble()
            }
        }
        // промежуток кончился (сотни переносов в одно место) — чуть выше соседа
        for (i in 1 until n) if (out[i] <= out[i - 1]) out[i] = out[i - 1].nextUp()
        return out.toList()
    }

    /** Индексы самой длинной строго возрастающей подпоследовательности известных значений. */
    fun longestIncreasing(values: List<Double?>): List<Int> {
        val tails = ArrayList<Int>()
        val prev = IntArray(values.size) { -1 }
        for ((i, v) in values.withIndex()) {
            if (v == null) continue
            var lo = 0
            var hi = tails.size
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (values[tails[mid]]!! < v) lo = mid + 1 else hi = mid
            }
            if (lo > 0) prev[i] = tails[lo - 1]
            if (lo == tails.size) tails.add(i) else tails[lo] = i
        }
        val out = ArrayList<Int>()
        var k = tails.lastOrNull() ?: -1
        while (k >= 0) {
            out.add(k)
            k = prev[k]
        }
        return out.reversed()
    }

    /** Число в JSON так, чтобы оно пережило запись журнала в файл: целое — целым (`1.0` и `1` журнал считает разными). */
    fun json(value: Double): JsonElement =
        if (value == Math.rint(value) && abs(value) < EXACT_DOUBLE) JsonPrimitive(value.toLong()) else JsonPrimitive(value)

    /**
     * Id элемента, добавленного на телефоне: один и тот же для пары (плейлист, трек), чтобы повторный снимок не плодил новых
     * строк. FNV-1a, 64 бита — как на iPhone (`pi_` + шестнадцатеричное без знака).
     */
    fun itemId(playlist: String, ref: String): String {
        var hash = FNV_OFFSET
        for (byte in "$playlist|$ref".toByteArray(Charsets.UTF_8)) {
            hash = hash xor (byte.toLong() and 0xff)
            hash *= FNV_PRIME
        }
        return "pi_" + java.lang.Long.toUnsignedString(hash, 16)
    }
}

/**
 * `playlist` и `playlist_item` ↔ [PlaylistStore]. Пришедшее не применяется по одному: [apply] только помечает плейлист, а
 * [finishApply] пересобирает помеченные из журнала разом (элемент может прийти раньше своего плейлиста — он ждёт в журнале
 * «чужим»). Повтор с каноническим id сохраняет своё место. Неотмеченный дубль с ПК остаётся «чужим» и с ПК не удаляется.
 */
class PlaylistSyncAdapter(
    private val store: PlaylistStore,
    private val now: () -> Long,
) : SyncAdapter {
    override val types: Set<String> = setOf("playlist", "playlist_item")

    /** Файл плейлистов не разобрался — пустой список не правда, снимок не снимаем. */
    override val canScan: Boolean get() = !store.degraded

    // оба поля — только под замком движка
    private val dirty = HashSet<String>()
    private val conflicting = mutableMapOf<SyncKey, JsonElement>()
    private val cards = TrackCards()

    private class Item(
        val key: String, val value: JsonElement, val foreign: Boolean, val ref: String, playlist: String,
    ) {
        val position: Double = value["position"].number ?: 0.0
        private val base = PlaylistOrder.itemId(playlist, ref)
        val original = key == base
        // Только собственный префикс и каноническое десятичное число от двух, без переполнения Int.
        val repeated = key.startsWith("${base}_r") && key.substring(base.length + 2).let { digits ->
            digits.isNotEmpty() && digits[0] != '0' && digits != "1" && digits.all { it in '0'..'9' }
        }
    }

    /** По одному обычному элементу на ref, плюс все явно размеченные повторы.
     * Ранее принятый элемент имеет приоритет перед произвольным чужим дублем. */
    private fun visible(items: List<Item>): List<Item> {
        val sorted = items.sortedWith(compareBy({ it.position }, { it.value["added_at"].longValue ?: 0L }, { it.key }))
        val primary = HashMap<String, Item>()
        for (item in sorted) {
            if (item.repeated) continue
            val old = primary[item.ref]
            if (old == null || (old.foreign && !item.foreign) ||
                (old.foreign == item.foreign && item.original && !old.original)
            ) primary[item.ref] = item
        }
        return sorted.filter { it.repeated || primary[it.ref] === it }
    }

    /** Сохраняем прежние id в порядке позиций даже при пропусках номеров.
     * При удалении [А, Б, А] → [Б, А] нужна именно вторая А после Б. */
    private fun previous(playlist: SonarPlaylist, known: List<Item>): List<Item?> {
        val tracks = playlist.tracks
        if (tracks.size < known.size && known.none { it.foreign }) {
            afterRemovals(playlist, known)?.let { return it }
            var cursor = 0
            val remaining = ArrayList<Item>(tracks.size)
            for (track in tracks) {
                // Соседние записи одного ref иногда различаются только подписью.
                while (cursor < known.size) {
                    val item = known[cursor++]
                    if (item.ref != track.ref || item.value["track"] != cards.of(track)) continue
                    remaining.add(item)
                    break
                }
            }
            if (remaining.size == tracks.size) return remaining
        }
        val byRef = HashMap<String, ArrayDeque<Item>>()
        for (item in known) if (!item.foreign) byRef.getOrPut(item.ref) { ArrayDeque() }.addLast(item)
        for (item in known) if (item.foreign) byRef.getOrPut(item.ref) { ArrayDeque() }.addLast(item)
        return tracks.map { byRef[it.ref]?.removeFirstOrNull() }
    }

    /** Журнал мог уже учесть часть удалений. Берём только оставшиеся шаги и проверяем весь результат. */
    private fun afterRemovals(playlist: SonarPlaylist, known: List<Item>): List<Item>? {
        val steps = playlist.removedSlots ?: return null
        val from = steps.indexOfFirst { it.beforeCount == known.size }
        if (from < 0) return null
        val remaining = known.toMutableList()
        for (i in from until steps.size) {
            val step = steps[i]
            if (step.beforeCount != remaining.size || step.indices.isEmpty()) return null
            var limit = remaining.size
            for (index in step.indices.asReversed()) {
                if (index !in 0 until limit) return null
                remaining.removeAt(index)
                limit = index
            }
        }
        if (remaining.size != playlist.tracks.size) return null
        for ((i, item) in remaining.withIndex()) {
            val track = playlist.tracks[i]
            if (item.ref != track.ref || item.value["track"] != cards.of(track)) return null
        }
        return remaining
    }

    /** Первый id по прежнему правилу. Повторы не занимают уже записанные в журнал номера, даже удалённые. */
    private class ItemIds(val playlist: String, val journal: SyncJournalView) {
        private val nextNumber = HashMap<String, Int>()

        fun assign(ref: String, known: Item?): String {
            val next = nextNumber.putIfAbsent(ref, 2)
            if (known != null) return known.key
            val base = PlaylistOrder.itemId(playlist, ref)
            if (next == null) return base
            var number = next
            var key: String
            do {
                key = "${base}_r${number++}"
            } while (journal.value("playlist_item", key) != null)
            nextNumber[ref] = number
            return key
        }
    }

    /** Живые элементы журнала по плейлистам. */
    private fun items(journal: SyncJournalView): Map<String, List<Item>> {
        val out = HashMap<String, MutableList<Item>>()
        for ((key, row) in journal.rows) {
            if (key.type != "playlist_item" || row.value.isNull) continue
            val playlist = row.value["playlist_id"].string ?: continue
            val ref = row.value["ref"].string ?: continue
            out.getOrPut(playlist) { ArrayList() } += Item(key.key, row.value, row.foreign, ref, playlist)
        }
        return out
    }

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> {
        val items = items(journal)
        val out = LinkedHashMap<SyncKey, JsonElement>()
        for (playlist in store.playlists.value) {
            out[SyncKey("playlist", playlist.id)] = playlistValue(playlist)
            val visible = visible(items[playlist.id].orEmpty())
            val savedIds = store.syncEntryIds(playlist)
            val previous = if (savedIds == null) previous(playlist, visible) else {
                val known = visible.associateBy { it.key }
                savedIds.mapIndexed { index, key -> known[key]?.takeIf { it.ref == playlist.tracks[index].ref } }
            }
            val positions = PlaylistOrder.positions(previous.map { it?.position })
            val ids = ItemIds(playlist.id, journal)
            for ((index, track) in playlist.tracks.withIndex()) {
                val prev = previous[index]
                val position = positions[index]
                val id = savedIds?.get(index) ?: ids.assign(track.ref, prev)
                val at = prev?.value?.get("added_at")?.longValue
                    ?: journal.value("playlist_item", id)?.get("added_at")?.longValue
                    ?: now()
                out[SyncKey("playlist_item", id)] = JsonObject(
                    linkedMapOf(
                        "playlist_id" to JsonPrimitive(playlist.id),
                        "ref" to JsonPrimitive(track.ref),
                        "position" to PlaylistOrder.json(position),
                        "added_at" to JsonPrimitive(at),
                        "track" to cards.of(track),
                    ),
                )
            }
        }
        return out
    }

    private fun playlistValue(playlist: SonarPlaylist): JsonElement = JsonObject(
        linkedMapOf(
            "name" to JsonPrimitive(playlist.name),
            "hidden" to JsonPrimitive(playlist.hidden),
            "source_ref" to (playlist.sourceRef?.let { JsonPrimitive(it) } ?: JsonNull),
            "created_at" to JsonPrimitive(playlist.createdAt),
            "updated_at" to JsonPrimitive(playlist.updatedAt),
            // состав совместного плейлиста ведёт сервер, но в снимке журнала он нужен: иначе следующий пересбор по одному
            // `playlist_item` возьмёт строку без него и плейлист «станет обычным»
            "owner" to (playlist.owner?.let { JsonObject(mapOf("username" to JsonPrimitive(it))) } ?: JsonNull),
            "collaborators" to JsonArray(
                playlist.collaborators.orEmpty().map { JsonObject(mapOf("username" to JsonPrimitive(it))) },
            ),
        ),
    )

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        if (change.type == "playlist") {
            dirty += change.key
            return false // применится в `finishApply`
        }
        val playlist = change.value["playlist_id"].string
        if (playlist != null) {
            dirty += playlist
        } else {
            // удалённый элемент: в журнале уже `null`, из какого он плейлиста — не узнать. Пересобрать все — безвредно
            // (снимок уже в журнале), запись файла всё равно одна
            dirty += store.playlists.value.map { it.id }
        }
        return false
    }

    override fun conflict(change: SyncChange, journal: SyncJournalView) {
        conflicting[SyncKey(change.type, change.key)] = change.value
    }

    private data class Decoded(val tracks: List<Track>, val ids: List<String>)

    private fun decode(knownTracks: List<Track>, entries: List<Item>): Decoded {
        val known = HashMap<String, Track>()
        for (track in knownTracks) known.putIfAbsent(track.ref, track)
        val decoded = HashMap<String, Track>()
        val usable = entries.filter { item ->
            val track = item.value["track"].decodeOrNull<Track>()?.takeIf { it.ref == item.ref }
                ?: known[item.ref] ?: return@filter false
            decoded[item.key] = track
            true
        }
        val ids = visible(usable).map { it.key }
        return Decoded(ids.map(decoded::getValue), ids)
    }

    /** Собираем входящую альтернативу поверх журнала, не помечая локальные изменения отправленными. */
    private fun preserveConflicts(journal: SyncJournalView) {
        if (conflicting.isEmpty()) return
        val incoming = conflicting.toMap()
        conflicting.clear()
        val affected = incoming.mapNotNull { (key, value) ->
            if (key.type == "playlist") key.key else value["playlist_id"].string ?: journal.value(key)?.get("playlist_id")?.string
        }.toSet()
        val alternative = object : SyncJournalView by journal {
            override val rows = journal.rows + incoming.mapValues { SyncJournal.Row(it.value, 0, 0) }
        }
        val groups = items(alternative)
        for (id in affected) {
            val local = store.playlist(id) ?: continue
            val head = incoming[SyncKey("playlist", id)] ?: journal.value("playlist", id) ?: continue
            if (head.isNull) continue
            val rows = decode(local.tracks, groups[id].orEmpty())
            val name = head["name"].string?.let(PlaylistMath::cleanName) ?: local.name
            store.rememberConflict(id, PlaylistVersion(VersionKind.Conflict, now(), name, rows.tracks, rows.ids))
        }
    }

    override fun finishApply(journal: SyncJournalView): Set<SyncKey> {
        preserveConflicts(journal)
        if (dirty.isEmpty()) return emptySet()
        val ids = dirty.sorted()
        dirty.clear()
        val items = items(journal)
        val upsert = ArrayList<SonarPlaylist>()
        val remove = HashSet<String>()
        val adopted = HashSet<SyncKey>()
        val entryIds = mutableMapOf<String, List<String>>()
        for (id in ids) {
            val key = SyncKey("playlist", id)
            // Элементы могут прийти раньше плейлиста. До шапки оставляем их в журнале.
            val value = journal.value(key) ?: continue
            adopted += key
            if (value.isNull) {
                if (store.playlist(id) != null) remove += id
                continue
            }
            val existing = store.playlist(id)
            val rows = decode(existing?.tracks.orEmpty(), items[id].orEmpty())
            entryIds[id] = rows.ids
            for (item in rows.ids) adopted += SyncKey("playlist_item", item)
            val stamp = now()
            upsert += SonarPlaylist(
                id = id,
                name = value["name"].string?.let(PlaylistMath::cleanName) ?: existing?.name ?: DEFAULT_NAME,
                tracks = rows.tracks,
                hidden = value["hidden"].bool ?: existing?.hidden ?: false,
                sourceRef = value["source_ref"].string,
                createdAt = value["created_at"].longValue ?: existing?.createdAt ?: stamp,
                updatedAt = value["updated_at"].longValue ?: existing?.updatedAt ?: stamp,
                owner = value["owner"]["username"].string,
                collaborators = value["collaborators"].array?.mapNotNull { it["username"].string },
            )
        }
        // Удалённые элементы уже отсутствуют в пересобранном списке.
        for ((key, row) in journal.rows) {
            if (key.type == "playlist_item" && row.value.isNull && row.foreign) adopted += key
        }
        store.applySynced(upsert = upsert, remove = remove, entryIds = entryIds)
        return adopted
    }

    private companion object {
        /** Имя плейлиста, которому сервер не прислал названия; сохраняется как данные, на экран идёт как есть. */
        const val DEFAULT_NAME = "Плейлист"
    }
}
