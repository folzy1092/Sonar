package com.folzy.sonar.core.sync

import com.folzy.sonar.core.library.TrackSourcePlan
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.array
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.isNull
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.storage.FollowedArtist
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.SavedAlbum
import com.folzy.sonar.core.storage.normalizeMoods
import kotlin.math.max
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Адаптеры синка для того, что уже есть на Android — порт `ios/Sonar/Core/Sync/StoreAdapters.swift`. Формат значений — как шлёт
// Windows (API.md §6): `like` {kind, added_at, track | album | artist} (kind — track / album / artist; договор —
// `windows/src/lib/like-sync.fixture.json`), `dislike` {artist, added_at}, `track_pref` {speed, lyrics_offset_ms, sound, source,
// moods}. **Менять во всех местах: iOS, Windows, Android.** `setting` на Android — только `privacy.*` (`PrivacySyncAdapter`,
// `PrivacySync.kt`): общего хранилища настроек нет (A7), остальные `setting` остаются в журнале чужими. Прослушивания
// (`PlayUpload.from`) пока не портированы: истории на Android нет (A6/A7).
// Адаптеры вызываются под замком движка из любого потока: хранилища потокобезопасны сами. Списки `LibraryStore` адаптеры
// собирают внутри `applySynced { state -> … }` — под замком хранилища, из актуального состояния (правка из интерфейса не теряется).

/**
 * Порядок Любимых через `added_at`: на ПК они идут по `added_at` убыванию, на телефоне их можно перетаскивать. Чтобы порядок
 * совпал везде, перетаскивание меняет `added_at` только перенесённого трека (середина между соседями), остальные сохраняют
 * свои — «самая длинная убывающая цепочка» известных времён остаётся, прочие встают между ней.
 */
object LikeOrder {
    /** Шаг между новыми временами (мс): чтобы между соседями оставалось место для переносов. */
    const val STEP: Long = 1000

    /** Времена для списка [order] (новые первыми), строго убывающие. [known] — прошлые `added_at`. */
    fun addedTimes(order: List<String>, known: Map<String, Long>, now: Long): List<Long> {
        val n = order.size
        if (n == 0) return emptyList()
        val anchors = longestDecreasing(order.map { known[it] })
        val out = LongArray(n)
        for (i in anchors) out[i] = known[order[i]] ?: 0
        // промежутки между якорями
        val bounds: List<Int?> = listOf<Int?>(null) + anchors + listOf<Int?>(null)
        for (b in 0 until bounds.size - 1) {
            val upper = bounds[b]
            val lower = bounds[b + 1]
            val start = (upper ?: -1) + 1
            val end = lower ?: n
            if (start >= end) continue
            when {
                upper != null && lower != null -> {
                    val hi = out[upper]
                    val lo = out[lower]
                    val span = (lower - upper).toLong()
                    for (i in start until end) out[i] = hi - (hi - lo) * (i - upper).toLong() / span
                }
                lower != null -> {
                    val top = max(now, out[lower] + lower.toLong() * STEP)
                    for (i in start until end) out[i] = top - i.toLong() * STEP
                }
                upper != null -> for (i in start until end) out[i] = out[upper] - (i - upper).toLong() * STEP
                else -> for (i in start until end) out[i] = now - i.toLong() * STEP
            }
        }
        // тесные промежутки (между соседями нет места) — сдвинуть вниз
        for (i in 1 until n) if (out[i] >= out[i - 1]) out[i] = out[i - 1] - 1
        return out.toList()
    }

    /** Индексы самой длинной строго убывающей подпоследовательности известных значений. */
    fun longestDecreasing(values: List<Long?>): List<Int> {
        // tails[k] — индекс конца цепочки длины k+1 с наибольшим концом
        val tails = ArrayList<Int>()
        val prev = IntArray(values.size) { -1 }
        for ((i, v) in values.withIndex()) {
            if (v == null) continue
            var lo = 0
            var hi = tails.size
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (values[tails[mid]]!! > v) lo = mid + 1 else hi = mid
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

    /** Куда вставить пришедший лайк со временем [t] в список с временами [times] (новые первыми). */
    fun insertIndex(t: Long, times: List<Long>): Int = times.indexOfFirst { it < t }.let { if (it < 0) times.size else it }
}

/** Карточки треков в формате синка: снимок снимается на каждую правку, а кодировать сотни треков каждый раз дорого. */
internal class TrackCards {
    private val cache = HashMap<Track, JsonElement>()

    fun of(track: Track): JsonElement = cache.getOrPut(track) {
        if (cache.size > MAX_CARDS) cache.clear()
        syncValueOf(track)
    }

    private companion object {
        const val MAX_CARDS = 20_000
    }
}

private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*pairs))

/**
 * Любимые треки, сохранённые альбомы и подписки на исполнителей (`like`, `kind` track / album / artist). [playlists] — где лежат
 * альбомы и исполнители; без него (null) они остаются «чужими» строками журнала.
 */
class LikesSyncAdapter(
    private val library: LibraryStore,
    private val playlists: PlaylistStore? = null,
    private val now: () -> Long,
) : SyncAdapter {
    override val types: Set<String> = setOf("like")
    override val canScan: Boolean get() = !library.degraded
    private val cards = TrackCards()

    private fun likedTimes(list: List<Track>, journal: SyncJournalView): List<Long> =
        LikeOrder.addedTimes(list.map { it.ref }, knownTimes(list, journal), now())

    private fun knownTimes(list: List<Track>, journal: SyncJournalView): Map<String, Long> {
        val known = HashMap<String, Long>()
        for (track in list) journal.value("like", track.ref)?.get("added_at")?.longValue?.let { known[track.ref] = it }
        return known
    }

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> {
        val out = LinkedHashMap<SyncKey, JsonElement>()
        val liked = library.liked.value
        for ((track, at) in liked.zip(likedTimes(liked, journal))) {
            out[SyncKey("like", track.ref)] =
                obj("kind" to JsonPrimitive("track"), "added_at" to JsonPrimitive(at), "track" to cards.of(track))
        }
        val store = playlists ?: return out
        if (store.degraded) {
            // файл медиатеки не разобрался — пустые списки не правда: оставляем строки журнала как есть, без «удалений»
            for ((key, row) in journal.rows) {
                if (key.type != "like" || row.foreign || row.value.isNull) continue
                val kind = row.value["kind"].string
                if (kind == "album" || kind == "artist") out[key] = row.value
            }
            return out
        }
        for (item in store.albums.value) {
            out[SyncKey("like", item.album.ref)] =
                obj("kind" to JsonPrimitive("album"), "added_at" to JsonPrimitive(item.addedAt), "album" to syncValueOf(item.album))
        }
        for (item in store.artists.value) {
            out[SyncKey("like", item.artist.ref)] =
                obj("kind" to JsonPrimitive("artist"), "added_at" to JsonPrimitive(item.addedAt), "artist" to syncValueOf(item.artist))
        }
        return out
    }

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        if (change.value.isNull) {
            // ключ может быть треком, альбомом или исполнителем — ищем везде
            library.applySynced { s ->
                if (s.liked.none { it.ref == change.key }) s else s.copy(liked = s.liked.filter { it.ref != change.key })
            }
            playlists?.applySynced(removeAlbums = setOf(change.key), removeArtists = setOf(change.key))
            return true
        }
        val kind = change.value["kind"].string ?: "track"
        if (kind == "album" || kind == "artist") return applyCollection(change, kind)
        if (kind != "track") return false
        var accepted = true
        // чтение, сборка и запись — под замком хранилища (`applySynced`): лайк из интерфейса, пришедший параллельно, не теряется
        library.applySynced { s ->
            val current = s.liked
            val existing = current.firstOrNull { it.ref == change.key }
            val track = change.value["track"].decodeOrNull<Track>() ?: existing
            if (track == null) {
                accepted = false
                return@applySynced s
            }
            val list = current.filter { it.ref != change.key }.toMutableList()
            val at = change.value["added_at"].longValue ?: now()
            list.add(LikeOrder.insertIndex(at, likedTimes(list, journal)), track)
            if (list == current) return@applySynced s
            s.copy(liked = list, likedAt = if (existing == null) s.likedAt + (track.ref to at) else s.likedAt)
        }
        return accepted
    }

    /**
     * Пачка живых строк разом: треки встают в Любимые одним `applySynced` (одна запись базы), как их ставил бы [apply] по одному.
     * Альбомы, исполнители и всё прочее идут поштучным путём — их мало.
     */
    override fun applyBatch(changes: List<SyncChange>, journal: SyncJournalView): Int {
        val tracks = ArrayList<SyncChange>()
        var restored = 0
        for (change in changes) {
            val kind = change.value["kind"].string ?: "track"
            if (change.value.isNull || kind != "track") {
                if (apply(change, journal)) restored++
            } else {
                tracks += change
            }
        }
        var restoredTracks = 0
        // под замком хранилища: список берётся и пишется одним куском (см. `apply`)
        library.applySynced { s ->
            restoredTracks = 0
            val current = s.liked
            val before = HashMap<String, Track>()
            for (track in current) before.putIfAbsent(track.ref, track)
            // без карточки и без своей копии трек не применить — как у `apply`, такой остаётся как есть
            val usable = tracks.mapNotNull { change ->
                (change.value["track"].decodeOrNull<Track>() ?: before[change.key])?.let { change to it }
            }
            if (usable.isEmpty()) return@applySynced s
            val refs = usable.mapTo(HashSet()) { it.first.key }
            val list = current.filter { it.ref !in refs }.toMutableList()
            val times = likedTimes(list, journal).toMutableList()
            val newDates = HashMap<String, Long>()
            for ((change, track) in usable) {
                val at = change.value["added_at"].longValue ?: now()
                val index = LikeOrder.insertIndex(at, times)
                list.add(index, track)
                times.add(index, at)
                if (change.key !in before) newDates[track.ref] = at
                restoredTracks++
            }
            if (list == current) s else s.copy(liked = list, likedAt = s.likedAt + newDates)
        }
        return restored + restoredTracks
    }

    /** Альбом или исполнитель из `like`. Нет карточки и нет своей записи — false (как трек без карточки). */
    private fun applyCollection(change: SyncChange, kind: String): Boolean {
        val store = playlists ?: return false
        val at = change.value["added_at"].longValue ?: now()
        if (kind == "album") {
            val existing = store.albums.value.firstOrNull { it.album.ref == change.key }
            // карточка с чужим ref не ложится под этот ключ: берём свою запись, нет её — отказ
            val card = change.value["album"].decodeOrNull<Album>()?.takeIf { it.ref == change.key }
            val album = card ?: existing?.album ?: return false
            store.applySynced(upsertAlbums = listOf(SavedAlbum(album, at)))
        } else {
            val existing = store.artists.value.firstOrNull { it.artist.ref == change.key }
            val card = change.value["artist"].decodeOrNull<Artist>()?.takeIf { it.ref == change.key }
            val artist = card ?: existing?.artist ?: return false
            store.applySynced(upsertArtists = listOf(FollowedArtist(artist, at)))
        }
        return true
    }
}

/** 👎 «Не интересно» (`dislike`). Артиста телефон не хранит — берём из прошлого значения или из трека ([artist]). */
class DislikesSyncAdapter(
    private val library: LibraryStore,
    private val artist: (String) -> String?,
    private val now: () -> Long,
) : SyncAdapter {
    override val types: Set<String> = setOf("dislike")
    override val canScan: Boolean get() = !library.degraded

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> {
        val out = LinkedHashMap<SyncKey, JsonElement>()
        for (ref in library.disliked.value) {
            val prev = journal.value("dislike", ref)
            val name = prev?.get("artist")?.string ?: artist(ref) ?: ""
            val at = prev?.get("added_at")?.longValue ?: now()
            out[SyncKey("dislike", ref)] = obj("artist" to JsonPrimitive(name), "added_at" to JsonPrimitive(at))
        }
        return out
    }

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        library.applySynced { s ->
            val set = if (change.value.isNull) s.disliked - change.key else s.disliked + change.key
            if (set == s.disliked) s else s.copy(disliked = set)
        }
        return true
    }
}

/**
 * Настройки трека (`track_pref`): звук трека (`LibraryStore.sounds`, `sound` + `speed` для старых клиентов), «Играть из»
 * (`LibraryStore.sources`, `source` — ключ сервиса или null), свои теги настроения (`LibraryStore.moods`, `moods` — массив
 * ключей или null) и сдвиг текста (`lyrics_offset_ms`).
 *
 * Хранилища сдвига текста на Android пока нет ([offsets] и [setOffset] — null): сдвиг, пришедший с ПК или iPhone, живёт только в
 * журнале и уходит обратно как был — чтобы строка трека с этим сдвигом не потеряла его и не затёрла чужой. Когда хранилище
 * появится, достаточно передать оба параметра.
 */
class TrackPrefsSyncAdapter(
    private val library: LibraryStore,
    private val offsets: (() -> Map<String, Int>)? = null,
    private val setOffset: ((String, Int?) -> Unit)? = null,
) : SyncAdapter {
    override val types: Set<String> = setOf("track_pref")
    override val canScan: Boolean get() = !library.degraded

    private fun journalOffsets(journal: SyncJournalView): Map<String, Int> {
        val out = HashMap<String, Int>()
        for ((key, row) in journal.rows) {
            if (key.type != "track_pref") continue
            val ms = row.value["lyrics_offset_ms"].int ?: continue
            if (ms != 0) out[key.key] = ms
        }
        return out
    }

    override fun snapshot(journal: SyncJournalView): Map<SyncKey, JsonElement> {
        val shifts = offsets?.invoke()?.filterValues { it != 0 } ?: journalOffsets(journal)
        val sounds = library.sounds.value
        val sources = library.sources.value
        val moods = library.moods.value
        val out = LinkedHashMap<SyncKey, JsonElement>()
        for (ref in sounds.keys + shifts.keys + sources.keys + moods.keys) {
            val sound = sounds[ref]?.let(TrackSoundSync::toSync)
            val source = sources[ref]?.raw
            val tags = normalizeMoods(moods[ref].orEmpty())
            val shift = shifts[ref]
            if (sound == null && source == null && tags.isEmpty() && shift == null) continue
            out[SyncKey("track_pref", ref)] = obj(
                "speed" to (sound?.let(TrackSoundSync::rate) ?: JsonNull),
                "lyrics_offset_ms" to (shift?.let { JsonPrimitive(it) } ?: JsonNull),
                "sound" to (sound ?: JsonNull),
                "source" to (source?.let { JsonPrimitive(it) } ?: JsonNull),
                "moods" to if (tags.isEmpty()) JsonNull else JsonArray(tags.map { JsonPrimitive(it) }),
            )
        }
        return out
    }

    override fun apply(change: SyncChange, journal: SyncJournalView): Boolean {
        val ref = change.key
        val value = change.value
        val newSound = TrackSoundSync.fromSync(value)
        // «Играть из»: неизвестный сервис — «Авто»
        val pin: ServiceID? = TrackSourcePlan.pin(value["source"].string)
        val tags = normalizeMoods(value["moods"].array?.mapNotNull { it.string }.orEmpty())
        library.applySynced { s ->
            val soundChanged = !sameSound(s.sounds[ref], newSound)
            val sourceChanged = s.sources[ref] != pin
            val moodsChanged = s.moods[ref].orEmpty() != tags
            if (!soundChanged && !sourceChanged && !moodsChanged) return@applySynced s
            s.copy(
                sounds = if (!soundChanged) s.sounds else if (newSound == null) s.sounds - ref else s.sounds + (ref to newSound),
                sources = if (!sourceChanged) s.sources else if (pin == null) s.sources - ref else s.sources + (ref to pin),
                moods = if (!moodsChanged) s.moods else if (tags.isEmpty()) s.moods - ref else s.moods + (ref to tags),
            )
        }
        val ms = value["lyrics_offset_ms"].int
        if (offsets != null && offsets.invoke()[ref] != ms) setOffset?.invoke(ref, ms)
        return true
    }

    /** Одинаковый звук, как бы ни была записана строка (пробелы, `1` и `1.0`). */
    private fun sameSound(stored: String?, incoming: String?): Boolean {
        if (stored == null || incoming == null) return stored == incoming
        if (stored == incoming) return true
        val a = TrackSoundSync.toSync(stored) ?: return false
        return a == TrackSoundSync.toSync(incoming)
    }
}
