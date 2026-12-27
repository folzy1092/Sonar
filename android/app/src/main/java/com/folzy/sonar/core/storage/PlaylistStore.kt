package com.folzy.sonar.core.storage

import android.util.Log
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.Covers
import com.folzy.sonar.core.library.PlaylistCompare
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.format.tn
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

// Зеркало iOS `Core/Storage/PlaylistStore.swift` (там же `PlaylistMath`, `PlaylistDuration`) и ПК `store/mod.rs`
// «плейлисты» (DB.md `playlists` + `playlist_items`). **Менять во всех местах: iOS, Windows, Android.**
// Имена полей JSON — как `CodingKeys` на iPhone: `collections.json` одинаковый.
// Отличия от iOS: `ListShareLive` (живая ссылка «Поделиться») появится с экраном «Поделиться»; `now` — Long (мс).

/** Только в collections.json. Места до удаления различают даже две соседние одинаковые карточки. */
@Serializable
data class PlaylistRemoval(
    @SerialName("before_count") val beforeCount: Int = 0,
    val indices: List<Int> = emptyList(),
)

/**
 * Свой плейлист Sonar — смешанный (`sc:`, `ym:`, `yt:` вместе). Треки лежат целиком, чтобы список открывался без сети.
 */
@Serializable
data class SonarPlaylist(
    val id: String,
    val name: String,
    val tracks: List<Track> = emptyList(),
    /** Скрыт из «Все» в Медиатеке (во вкладке «Плейлисты» виден). */
    val hidden: Boolean = false,
    /** `scpl:…` / `ympl:…`, если перенесён из сервиса. */
    @SerialName("source_ref") val sourceRef: String? = null,
    /** Миллисекунды с 1970 — как `created_at` / `updated_at` в DB.md. */
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("updated_at") val updatedAt: Long = 0,
    /** Совместный плейлист (API.md «Совместные плейлисты»): ник владельца; состав ведёт сервер, приходит синком. */
    val owner: String? = null,
    val collaborators: List<String>? = null,
    /** Подсказка для локального журнала, в данные обмена не входит. */
    @SerialName("removed_slots") val removedSlots: List<PlaylistRemoval>? = null,
) {
    /** Совместный — есть хотя бы один участник кроме владельца. */
    val isCollab: Boolean get() = !collaborators.isNullOrEmpty()

    /** Я владелец (или плейлист обычный — тогда тоже я). */
    fun owned(by: String?): Boolean = owner == null || owner == by

    val durationMs: Long get() = tracks.sumOf { it.durationMs.toLong() }

    /** Коллаж без повторов (`Covers`): 4 разные обложки или одна первая, как на ПК. */
    val covers: List<String> get() = Covers.collage(tracks)
}

/** Сохранённый альбом — `likes` с `kind = album` (DB.md). */
@Serializable
data class SavedAlbum(
    val album: Album,
    @SerialName("added_at") val addedAt: Long,
)

/** Исполнитель, на которого подписан, — `likes` с `kind = artist` (DB.md). */
@Serializable
data class FollowedArtist(
    val artist: Artist,
    @SerialName("added_at") val addedAt: Long,
)

/** Итог [PlaylistMath.add]. */
data class AddResult(val list: List<Track>, val added: Int)

/** Итог [PlaylistMath.removing]: новый список и реально убранное — по возрастанию места. */
data class RemoveResult(val list: List<Track>, val removed: List<PlaylistSpot>)

/** Правила плейлистов без хранения — их гоняют тесты. */
object PlaylistMath {
    const val MAX_NAME = 100

    /** Название без пробелов по краям, не длиннее 100 знаков (символов Unicode); пустое — null. */
    fun cleanName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.codePointCount(0, trimmed.length) <= MAX_NAME) return trimmed
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_NAME))
    }

    /**
     * Добавить треки в начало или в конец (`general.add_position`). Уже лежащие в списке и повторы внутри
     * добавляемых пропускаются. Возвращает новый список и сколько добавилось.
     */
    fun add(new: List<Track>, to: List<Track>, atStart: Boolean): AddResult {
        val refs = to.mapTo(HashSet()) { it.ref }
        val fresh = new.filter { refs.add(it.ref) }
        if (fresh.isEmpty()) return AddResult(to, 0)
        return AddResult(if (atStart) fresh + to else to + fresh, fresh.size)
    }

    /** Берём каждое исходное вхождение ровно один раз. Чего нет в order — убрано,
     * неизвестные ref и повторы сверх имеющегося количества — пропущены. */
    fun reorder(list: List<Track>, order: List<String>): List<Track> {
        val byRef = HashMap<String, ArrayDeque<Track>>()
        for (track in list) byRef.getOrPut(track.ref) { ArrayDeque(1) }.addLast(track)
        return order.mapNotNull { ref -> byRef[ref]?.removeFirstOrNull() }
    }

    /**
     * Убрать треки по местам: чужие копии того же ref остаются. Место, где теперь лежит другой трек (список
     * успел поменяться), пропускается. Возвращает новый список и реально убранное — по возрастанию места.
     */
    fun removing(spots: List<PlaylistSpot>, from: List<Track>): RemoveResult {
        val seen = HashSet<Int>()
        val valid = spots
            .filter { it.index in from.indices && from[it.index].ref == it.track.ref && seen.add(it.index) }
            .sortedBy { it.index }
        if (valid.isEmpty()) return RemoveResult(from, emptyList())
        val gone = valid.mapTo(HashSet()) { it.index }
        return RemoveResult(from.filterIndexed { index, _ -> index !in gone }, valid)
    }

    /**
     * Вернуть убранное на прежние места (по возрастанию места — порядок списка восстанавливается точно); если
     * список короче, чем был, трек встаёт в конец.
     */
    fun restoring(spots: List<PlaylistSpot>, into: List<Track>): List<Track> {
        val out = into.toMutableList()
        for (spot in spots.sortedBy { it.index }) out.add(minOf(spot.index, out.size), spot.track)
        return out
    }

    /** «Новый плейлист», «Новый плейлист 2», … — первое свободное название. */
    fun freeName(base: String, taken: List<String>): String {
        val names = taken.mapTo(HashSet()) { it.lowercase() }
        if (base.lowercase() !in names) return base
        var n = 2
        while ("$base $n".lowercase() in names) n++
        return "$base $n"
    }
}

/** Длительность списка, как `durationText` на ПК (`lib/format.ts`): «51 мин», «6 часов 51 мин». */
object PlaylistDuration {
    private const val MS_IN_MINUTE = 60_000.0
    private const val MINUTES_IN_HOUR = 60

    /** Часы и минуты из миллисекунд (минуты округлены). */
    fun parts(ms: Long): Pair<Int, Int> {
        val total = Math.round(maxOf(0L, ms) / MS_IN_MINUTE).toInt()
        return total / MINUTES_IN_HOUR to total % MINUTES_IN_HOUR
    }

    fun text(ms: Long): String {
        val (h, m) = parts(ms)
        val minutes = t("{m} мин", mapOf("m" to m.toString()))
        if (h <= 0) return minutes
        val hours = "$h " + tn(h, "час", "часа", "часов")
        return if (m > 0) "$hours $minutes" else hours
    }
}

/**
 * Своя медиатека Sonar на телефоне (в синк — A4): плейлисты (смешанные, перенесённые из сервисов), сохранённые
 * альбомы и исполнители с подпиской — как на ПК. JSON в `collections.json`. Новые сверху.
 *
 * Запись — на фоновом потоке ([writer], один поток, подряд идущие правки склеиваются в последний снимок), файл
 * пишется через временный и переименование. Файл есть, а разобрать не вышло — [degraded]: пустые списки не
 * правда, синк не должен слать из них удаления, а запись пропускается, чтобы не затереть файл.
 */
class PlaylistStore(
    private val file: File,
    /** Часы, мс Unix — тесты подставляют свои. */
    var now: () -> Long = System::currentTimeMillis,
    private val writer: Executor = defaultWriter,
) {
    @Serializable
    private data class Snapshot(
        val playlists: List<SonarPlaylist> = emptyList(),
        val albums: List<SavedAlbum>? = null,
        val artists: List<FollowedArtist>? = null,
        val imports: Map<String, ImportReceipt>? = null,
        val history: Map<String, PlaylistHistory>? = null,
    )

    private val lock = Any()
    private val receipts = mutableMapOf<String, ImportReceipt>()
    private val diskLock = Any()
    private val histories = mutableMapOf<String, PlaylistHistory>()
    internal val versionRevision = MutableStateFlow(0L)
    internal var importProfile: () -> String? = { null }
    // Читаем StateFlow, не берём блокировку AccountStore из-под блокировки списка.
    internal var ownerGeneration: () -> Long = { 0L }
    internal var limited: () -> Boolean = { false }

    internal fun selection(list: SonarPlaylist, generation: Long, offline: Boolean): PlaylistSelection = synchronized(lock) {
        val limit = list.rowLimit(limited())
        val profile = importProfile()
        val ids = history(list, profile).ids
        PlaylistSelection(list, generation, profile, offline, limit, PlaylistAccess(ids, limit))
    }

    internal fun matches(selection: PlaylistSelection): Boolean = synchronized(lock) {
        val current = playlist(selection.list.id) ?: return false
        selection.owner == ownerGeneration() && selection.profile == importProfile() && current == selection.list &&
            selection.limit == current.rowLimit(limited()) &&
            (histories[current.id]?.takeIf { it.profile == importProfile() }?.ids ?: selection.access.ids) == selection.access.ids
    }

    private val pendingWrite = AtomicReference<Snapshot?>(null)

    private val playlistsFlow = MutableStateFlow<List<SonarPlaylist>>(emptyList())
    private val albumsFlow = MutableStateFlow<List<SavedAlbum>>(emptyList())
    private val artistsFlow = MutableStateFlow<List<FollowedArtist>>(emptyList())

    /** Новые сверху. */
    val playlists: StateFlow<List<SonarPlaylist>> = playlistsFlow.asStateFlow()
    val albums: StateFlow<List<SavedAlbum>> = albumsFlow.asStateFlow()
    val artists: StateFlow<List<FollowedArtist>> = artistsFlow.asStateFlow()

    /** Файл медиатеки есть, но не разобрался: списки пусты не по-настоящему (синк не шлёт из них удаления). */
    @Volatile
    var degraded: Boolean = false
        private set

    /** Любое изменение — журнал синка сверяет снимок (A4). Вызывается на потоке, который менял. */
    @Volatile
    var onChange: (() -> Unit)? = null

    init {
        if (file.exists()) {
            try {
                val snapshot = SonarJson.decodeFromString(Snapshot.serializer(), file.readText(Charsets.UTF_8))
                receipts.putAll(snapshot.imports.orEmpty())
                for (list in snapshot.playlists) {
                    val saved = snapshot.history?.get(list.id) ?: continue
                    if (saved.ids.size == list.tracks.size && saved.ids.toSet().size == saved.ids.size) histories[list.id] = saved
                }
                playlistsFlow.value = snapshot.playlists
                albumsFlow.value = snapshot.albums.orEmpty()
                artistsFlow.value = snapshot.artists.orEmpty()
            } catch (e: SerializationException) {
                degraded = true
            } catch (e: IllegalArgumentException) {
                degraded = true
            } catch (e: IOException) {
                degraded = true
            }
        }
    }

    // region Плейлисты

    fun playlist(id: String): SonarPlaylist? = playlists.value.firstOrNull { it.id == id }

    /** Перенесённый из сервиса (`scpl:…` / `ympl:…`), если он уже есть. */
    fun playlistBySource(ref: String): SonarPlaylist? = playlists.value.firstOrNull { it.sourceRef == ref }

    fun contains(ref: String, id: String): Boolean = playlist(id)?.tracks?.any { it.ref == ref } ?: false

    /** Есть ли место ещё под один свой плейлист (Sonar Deep, `FreeTestMode.roomForPlaylist`); тесты — всегда. */
    @Volatile var roomFor: (count: Int) -> Boolean = { true }

    /** Копия предпросмотра сохраняет места всех вхождений, в том числе закреплённых повторов. */
    internal fun createSetCopy(name: String, tracks: List<Track>): String? =
        createPlaylist(name, tracks, sourceRef = null, keepOccurrences = true)

    /** Новый плейлист; пустое название или нет места (предел без Sonar Deep) — null. Возвращает id. */
    fun create(name: String, tracks: List<Track> = emptyList(), sourceRef: String? = null): String? =
        createPlaylist(name, tracks, sourceRef, keepOccurrences = false)

    internal fun createImported(name: String, tracks: List<Track>, sourceRef: String?, keepRepeats: Boolean = false): String? =
        createPlaylist(name, tracks, sourceRef, keepOccurrences = keepRepeats, imported = true)

    /** Записать приватность до того, как новый список увидят наблюдатели и синхронизация. */
    internal fun createPrivate(name: String, tracks: List<Track>, hide: (String) -> Boolean): String? =
        if (tracks.isEmpty()) null else createPlaylist(name, tracks, null, keepOccurrences = false, beforeInsert = hide)

    private fun createPlaylist(
        name: String, tracks: List<Track>, sourceRef: String?, keepOccurrences: Boolean, imported: Boolean = false,
        beforeInsert: ((String) -> Boolean)? = null,
    ): String? {
        val generation = ownerGeneration()
        val profile = if (imported || keepOccurrences) importProfile() else null
        val clean = PlaylistMath.cleanName(name) ?: return null
        if (!roomFor(playlistsFlow.value.size)) return null
        val list = if (keepOccurrences) tracks.toList() else PlaylistMath.add(tracks, emptyList(), atStart = false).list
        if (limited() && list.size > PlaylistCompare.FREE_ROWS) return null
        val id = "pl_" + UUID.randomUUID().toString().replace("-", "").take(ID_LENGTH).lowercase()
        if (beforeInsert != null && !beforeInsert(id)) return null
        synchronized(lock) {
            val stamp = now()
            if (generation != ownerGeneration() || (limited() && list.size > PlaylistCompare.FREE_ROWS)) return null
            val created = SonarPlaylist(id, clean, list, hidden = false, sourceRef = sourceRef, createdAt = stamp, updatedAt = stamp)
            if (keepOccurrences || imported) histories[id] = PlaylistHistory(profile, created.entryIds(), importedRepeats = imported && keepOccurrences)
            if (imported) receipts[id] = ImportReceipt(profile, sourceRef, stamp, list.mapTo(linkedSetOf()) { it.ref }, entries = histories[id]?.ids?.toSet())
            playlistsFlow.value = listOf(created) + playlistsFlow.value
            save()
        }
        notifyChanged()
        return id
    }

    private fun history(list: SonarPlaylist, profile: String?): PlaylistHistory =
        histories[list.id]?.takeIf { it.profile == profile && it.ids.size == list.tracks.size }
            ?: PlaylistHistory(profile, list.entryIds())

    internal fun syncEntryIds(list: SonarPlaylist): List<String>? {
        val profile = importProfile()
        return synchronized(lock) {
            histories[list.id]?.takeIf {
                it.profile == profile && (it.versions.isNotEmpty() || it.importedRepeats) && it.ids.size == list.tracks.size && playlist(list.id) == list
            }?.ids
        }
    }

    internal fun versions(id: String): List<PlaylistVersion> {
        val profile = importProfile()
        return synchronized(lock) { histories[id]?.takeIf { it.profile == profile }?.versions.orEmpty() }
    }

    internal fun reviewVersion(id: String, target: PlaylistVersion): VersionReview? {
        val profile = importProfile()
        return synchronized(lock) {
            val current = playlist(id) ?: return null
            val active = history(current, profile)
            if (!target.valid() || target !in active.versions) return null
            VersionReview(current, active.ids, target)
        }
    }

    /** Ручная версия и возврат записываются на IO вместе со списком. При сбое исходный список остаётся в памяти. */
    internal fun saveVersion(expected: SonarPlaylist): Boolean = commitVersion(expected, null)

    internal fun restoreVersion(review: VersionReview): Boolean = commitVersion(review.before, review)

    private fun commitVersion(expected: SonarPlaylist, review: VersionReview?): Boolean {
        val profile = importProfile()
        synchronized(lock) {
            val id = expected.id
            if (degraded || playlist(id) != expected || expected.owner != null || expected.isCollab) return false
            val current = history(expected, profile)
            val selected = review?.selected
            if (selected != null && (current.ids != review.currentIds || selected !in current.versions || !selected.valid())) return false
            val stamp = now()
            val backup = PlaylistVersion(
                if (selected == null) VersionKind.Manual else VersionKind.BeforeRestore,
                stamp, expected.name, expected.tracks, current.ids,
            )
            val next = if (selected == null) expected else expected.copy(
                name = selected.name, tracks = selected.tracks, removedSlots = null, updatedAt = stamp,
            )
            val history = current.adding(backup).withIds(selected?.ids ?: current.ids)
            val lists = playlistsFlow.value.map { if (it.id == id) next else it }
            val updated = receipts[id]?.observing(expected, next, current.ids, history.ids)
            val snapshot = snapshot().copy(
                playlists = lists,
                history = histories + (id to history),
                imports = if (updated != null) receipts + (id to updated) else receipts.toMap().ifEmpty { null },
            )
            synchronized(diskLock) {
                if (!writeSnapshot(snapshot)) return false
                pendingWrite.set(null)
            }
            histories[id] = history
            if (updated != null) receipts[id] = updated
            playlistsFlow.value = lists
            versionRevision.value++
        }
        if (review != null) notifyChanged()
        return true
    }

    internal fun rememberConflict(id: String, incoming: PlaylistVersion) {
        val profile = importProfile()
        synchronized(lock) {
            val local = playlist(id) ?: return
            if (degraded || local.owner != null || local.isCollab || !incoming.valid()) return
            val current = history(local, profile)
            if (incoming.matches(local, current.ids)) return
            histories[id] = current.adding(incoming)
            versionRevision.value++
            save()
        }
    }

    internal fun importUndo(id: String): ImportUndo? {
        val profile = importProfile()
        return synchronized(lock) {
            val list = playlist(id) ?: return null
            val receipt = receipts[id] ?: return null
            if (degraded || !receipt.belongsTo(list, profile)) return null
            val ids = histories[id]?.ids
            if (receipt.entries != null && ids?.size != list.tracks.size) return null
            ImportUndo(list, receipt, ids)
        }
    }

    /** Условия подтверждения сверяем повторно в той же транзакции, что и запись. */
    internal fun undoImport(preview: ImportUndo): Boolean {
        val profile = importProfile()
        synchronized(lock) {
            val before = preview.before
            val receipt = receipts[before.id] ?: return false
            if (degraded || receipt != preview.receipt || !receipt.belongsTo(before, profile) || playlist(before.id) != before) return false
            if (histories[before.id]?.ids != preview.ids) return false
            val nextHistory = histories.toMutableMap()
            val lists = if (preview.removesPlaylist) {
                nextHistory.remove(before.id)
                playlistsFlow.value.filterNot { it.id == before.id }
            } else {
                val remaining = before.afterRemoval(preview.retained) {
                    preview.removed.sorted()
                }.copy(sourceRef = null, updatedAt = now())
                nextHistory[before.id]?.let { history ->
                    nextHistory[before.id] = history.withIds(history.ids.filterIndexed { i, _ -> i !in preview.removed })
                }
                playlistsFlow.value.map { if (it.id == before.id) remaining else it }
            }
            val next = snapshot().copy(
                playlists = lists, history = nextHistory.ifEmpty { null },
                imports = (receipts - before.id).ifEmpty { null },
            )
            synchronized(diskLock) {
                if (!writeSnapshot(next)) return false
                pendingWrite.set(null)
            }
            receipts.remove(before.id)
            histories.clear()
            histories.putAll(nextHistory)
            playlistsFlow.value = lists
        }
        notifyChanged()
        return true
    }

    fun rename(id: String, name: String) {
        val clean = PlaylistMath.cleanName(name) ?: return
        edit(id) { it.copy(name = clean) }
    }

    fun setHidden(id: String, hidden: Boolean) {
        edit(id) { it.copy(hidden = hidden) }
    }

    fun delete(id: String) {
        synchronized(lock) {
            if (playlistsFlow.value.none { it.id == id }) return
            receipts.remove(id)
            histories.remove(id)
            playlistsFlow.value = playlistsFlow.value.filter { it.id != id }
            save()
        }
        notifyChanged()
    }

    /** Добавить треки; возвращает, сколько добавилось (уже лежащие пропускаются). */
    fun add(tracks: List<Track>, id: String, atStart: Boolean, expected: SonarPlaylist? = null): Int {
        var added = 0
        edit(id, skipIf = { list ->
            val next = PlaylistMath.add(tracks, list.tracks, atStart)
            (expected != null && expected != list) || next.added == 0 || next.list.size > (list.rowLimit(limited()) ?: Int.MAX_VALUE)
        }) {
            val result = PlaylistMath.add(tracks, it.tracks, atStart)
            added = result.added
            it.copy(tracks = result.list, removedSlots = null)
        }
        return added
    }

    fun remove(refs: Set<String>, id: String) {
        if (refs.isEmpty()) return
        edit(id, skipIf = { current -> current.tracks.none { it.ref in refs } }) { current ->
            current.afterRemoval(current.tracks.filter { it.ref !in refs }) {
                current.tracks.indices.filter { current.tracks[it].ref in refs }
            }
        }
    }

    /**
     * Убрать треки по местам ([PlaylistMath.removing]): остальные копии того же ref остаются. Возвращает убранное —
     * с ним [restore] вернёт треки на те же места.
     */
    fun removeAt(spots: List<PlaylistSpot>, id: String): List<PlaylistSpot> = removeChecked(spots, id, null)

    /** Квитанция живёт только до закрытия плашки. Восстановить можно те же места один раз и в том же профиле. */
    private class Removal(
        val before: SonarPlaylist, val ids: List<String>?, val owner: Long, val profile: String?,
        val remaining: List<Track>, val keptIds: List<String>?, private val spots: List<PlaylistSpot>,
    ) : AbstractList<PlaylistSpot>() {
        var consumed = false
        override val size get() = spots.size
        override fun get(index: Int) = spots[index]
    }

    internal fun removeChecked(spots: List<PlaylistSpot>, id: String, expected: PlaylistSelection?): List<PlaylistSpot> {
        var removed: List<PlaylistSpot> = emptyList()
        edit(id, skipIf = {
            (expected != null && (expected.list.id != id || !matches(expected))) ||
                PlaylistMath.removing(spots, it.tracks).removed.isEmpty()
        }, updateIds = { ids, _ ->
            val gone = removed.mapTo(hashSetOf()) { it.index }
            ids.filterIndexed { index, _ -> index !in gone }
        }) {
            val result = PlaylistMath.removing(spots, it.tracks)
            // На старом устройстве у списка ещё может не быть истории. Зафиксируем номера
            // повторов до первого удаления, иначе выжившая копия получит ID удалённой.
            if (id !in histories && it.owner == null && !it.isCollab) {
                val seen = hashSetOf<String>()
                if (it.tracks.any { track -> !seen.add(track.ref) }) {
                    histories[id] = PlaylistHistory(importProfile(), expected?.access?.ids ?: it.entryIds())
                }
            }
            val ids = histories[id]?.ids
            val gone = result.removed.mapTo(hashSetOf()) { spot -> spot.index }
            removed = Removal(it, ids, ownerGeneration(), importProfile(), result.list,
                ids?.filterIndexed { index, _ -> index !in gone }, result.removed)
            it.afterRemoval(result.list) { result.removed.map { spot -> spot.index } }
        }
        return removed
    }

    private fun SonarPlaylist.afterRemoval(remaining: List<Track>, indices: () -> List<Int>): SonarPlaylist {
        val seen = HashSet<String>()
        val remember = remaining.isNotEmpty() && (removedSlots != null || tracks.any { !seen.add(it.ref) })
        val steps = if (remember) removedSlots.orEmpty() + PlaylistRemoval(tracks.size, indices()) else null
        return copy(tracks = remaining, removedSlots = steps)
    }

    /** «Отменить» после [removeAt]: треки встают на прежние места. Возвращает, сколько вернулось. */
    fun restore(spots: List<PlaylistSpot>, id: String): Int {
        if (spots.isEmpty()) return 0
        val undo = spots as? Removal
        var count = 0
        edit(id, skipIf = { list ->
            if (undo == null) {
                spots.size > (list.rowLimit(limited()) ?: Int.MAX_VALUE) - list.tracks.size
            } else {
                // При обмене создаются новые объекты даже для того же состава. Сверяем
                // содержимое и ID всех выживших записей, а не ссылку на старый список.
                val currentIds = histories[id]?.ids
                val expectedIds = undo.keptIds ?: if (currentIds != null) list.entryIds() else null
                undo.consumed || undo.owner != ownerGeneration() || undo.profile != importProfile() || undo.before.id != id ||
                    undo.before.createdAt != list.createdAt || undo.before.owner != list.owner || undo.before.isCollab != list.isCollab ||
                    list.tracks != undo.remaining || currentIds != expectedIds
            }
        }, updateIds = { ids, after ->
            undo?.ids ?: run {
                val order = ids.toMutableList<String?>()
                for (spot in spots.sortedBy { it.index }) order.add(minOf(spot.index, order.size), null)
                after.entryIds(order, histories[id]?.retired.orEmpty())
            }
        }) {
            count = spots.size
            undo?.consumed = true
            // После отдельного обмена удалённый повтор уже отмечен в журнале.
            // Передаём ровно исходные идентификаторы, а не новый номер повтора.
            if (undo?.ids != null) histories[id]?.let { old -> histories[id] = old.copy(importedRepeats = true) }
            it.copy(tracks = undo?.before?.tracks ?: PlaylistMath.restoring(spots, it.tracks), removedSlots = null)
        }
        return count
    }

    /** Новый порядок (режим выбора): чего нет в order — убрано. */
    fun setOrder(order: List<String>, id: String) {
        edit(id, skipIf = { PlaylistMath.reorder(it.tracks, order) == it.tracks }) {
            it.copy(tracks = PlaylistMath.reorder(it.tracks, order), removedSlots = null)
        }
    }

    /** Одна правка плейлиста: [skipIf] — ничего не менять, [change] — новый вид; `updatedAt` обновляется. */
    private fun edit(
        id: String,
        skipIf: (SonarPlaylist) -> Boolean = { false },
        updateIds: ((List<String>, SonarPlaylist) -> List<String>)? = null,
        change: (SonarPlaylist) -> SonarPlaylist,
    ) {
        synchronized(lock) {
            val list = playlistsFlow.value
            val index = list.indexOfFirst { it.id == id }
            if (index < 0 || skipIf(list[index])) return
            val edited = change(list[index]).copy(updatedAt = now())
            val previousIds = histories[id]?.ids
            histories[id]?.let {
                histories[id] = if (updateIds == null) it.afterEdit(list[index], edited) else it.withIds(updateIds(it.ids, edited))
            }
            receipts[id]?.let { receipts[id] = it.observing(list[index], edited, previousIds, histories[id]?.ids) }
            playlistsFlow.value = list.toMutableList().also { it[index] = edited }
            save()
        }
        notifyChanged()
    }

    // endregion

    // region Альбомы и исполнители

    fun isSaved(albumRef: String): Boolean = albums.value.any { it.album.ref == albumRef }

    /** «Сохранить в медиатеку» / «Убрать из медиатеки». Возвращает, сохранён ли теперь. */
    fun toggleSave(album: Album): Boolean {
        val saved = synchronized(lock) {
            val current = albumsFlow.value
            val nowSaved = current.none { it.album.ref == album.ref }
            albumsFlow.value =
                if (nowSaved) listOf(SavedAlbum(album, now())) + current else current.filter { it.album.ref != album.ref }
            save()
            nowSaved
        }
        notifyChanged()
        return saved
    }

    fun isFollowed(artistRef: String): Boolean = artists.value.any { it.artist.ref == artistRef }

    /** «Подписаться» / «Вы подписаны». Возвращает, подписан ли теперь. */
    fun toggleFollow(artist: Artist): Boolean {
        val followed = synchronized(lock) {
            val current = artistsFlow.value
            val nowFollowed = current.none { it.artist.ref == artist.ref }
            artistsFlow.value =
                if (nowFollowed) listOf(FollowedArtist(artist, now())) + current else current.filter { it.artist.ref != artist.ref }
            save()
            nowFollowed
        }
        notifyChanged()
        return followed
    }

    // endregion

    // region Синк (A4)

    /**
     * Пришло с другого устройства: заменить плейлисты [upsert] целиком (новые встают по `createdAt`, новые сверху),
     * убрать [remove]. Одна запись файла на всю пачку — 400 треков с ПК не пишутся 400 раз.
     */
    fun applySynced(
        upsert: List<SonarPlaylist>, remove: Set<String> = emptySet(), entryIds: Map<String, List<String>> = emptyMap(),
    ) {
        if (upsert.isEmpty() && remove.isEmpty()) return
        val profile = importProfile()
        synchronized(lock) {
            receipts.keys.removeAll(remove)
            histories.keys.removeAll(remove)
            var historyChanged = false
            val list = playlistsFlow.value.filter { it.id !in remove }.toMutableList()
            for (incoming in upsert) {
                val playlist = incoming.copy(removedSlots = null)
                val index = list.indexOfFirst { it.id == playlist.id }
                val previousIds = histories[playlist.id]?.ids
                val ids = entryIds[playlist.id]
                if (ids != null && ids.size == playlist.tracks.size && ids.toSet().size == ids.size) {
                    val local = list.getOrNull(index)
                    var history = local?.let { history(it, profile) } ?: PlaylistHistory(profile, ids)
                    if (local != null && local.owner == null && !local.isCollab &&
                        (local.name != playlist.name || local.tracks != playlist.tracks || history.ids != ids)) {
                        history = history.adding(PlaylistVersion(VersionKind.BeforeSync, now(), local.name, local.tracks, history.ids))
                        versionRevision.value++
                    }
                    val next = history.withIds(ids)
                    if (histories[playlist.id] != next) historyChanged = true
                    histories[playlist.id] = next
                } else if (index >= 0) {
                    histories[playlist.id]?.let { histories[playlist.id] = it.afterEdit(list[index], playlist) }
                }
                if (index >= 0) {
                    receipts[playlist.id]?.let { receipts[playlist.id] = it.observing(list[index], playlist, previousIds, histories[playlist.id]?.ids) }
                    list[index] = playlist
                } else {
                    val at = list.indexOfFirst { it.createdAt < playlist.createdAt }
                    list.add(if (at < 0) list.size else at, playlist)
                }
            }
            if (list == playlistsFlow.value) {
                if (historyChanged) save()
                return
            }
            playlistsFlow.value = list
            save()
        }
        notifyChanged()
    }

    /**
     * Пришло с другого устройства (`like` с `kind` album / artist): вставить или обновить, убрать по ключу.
     * Порядок — по `addedAt` убыванию. Одна запись файла на пачку; ничего не поменялось — файл не пишется.
     * Чего нет в пачке, не удаляется: удаляет только явный `remove*`.
     */
    fun applySynced(
        upsertAlbums: List<SavedAlbum> = emptyList(),
        removeAlbums: Set<String> = emptySet(),
        upsertArtists: List<FollowedArtist> = emptyList(),
        removeArtists: Set<String> = emptySet(),
    ) {
        synchronized(lock) {
            val newAlbums = upsertByAdded(
                albumsFlow.value.filter { it.album.ref !in removeAlbums }, upsertAlbums, key = { it.album.ref }, added = { it.addedAt },
            )
            val newArtists = upsertByAdded(
                artistsFlow.value.filter { it.artist.ref !in removeArtists }, upsertArtists, key = { it.artist.ref }, added = { it.addedAt },
            )
            if (newAlbums == albumsFlow.value && newArtists == artistsFlow.value) return
            albumsFlow.value = newAlbums
            artistsFlow.value = newArtists
            save()
        }
        notifyChanged()
    }

    /** Существующую убираем и ставим заново: новое `addedAt` меняет место в списке (новые сверху). */
    private fun <T> upsertByAdded(base: List<T>, upsert: List<T>, key: (T) -> String, added: (T) -> Long): List<T> {
        val out = base.toMutableList()
        for (item in upsert) {
            out.removeAll { key(it) == key(item) }
            val at = out.indexOfFirst { added(it) < added(item) }
            out.add(if (at < 0) out.size else at, item)
        }
        return out
    }

    // endregion

    // region Файл

    /** Под [lock]: снимок текущих списков уходит в очередь записи; в [degraded] файл не трогаем. */
    private fun save() {
        if (degraded) {
            warn("файл collections.json не разобран, запись пропущена")
            return
        }
        pendingWrite.set(snapshot())
        writer.execute(::flushPending)
    }

    private fun snapshot() = Snapshot(
        playlistsFlow.value, albumsFlow.value, artistsFlow.value,
        receipts.toMap().ifEmpty { null }, histories.toMap().ifEmpty { null },
    )

    private fun flushPending() {
        synchronized(diskLock) {
            val snapshot = pendingWrite.getAndSet(null) ?: return
            writeSnapshot(snapshot)
        }
    }

    private fun writeSnapshot(snapshot: Snapshot): Boolean {
        try {
            val text = SonarJson.encodeToString(Snapshot.serializer(), snapshot)
            writeAtomically(text)
            return true
        } catch (e: IOException) {
            warn("не записалось: ${e.message}")
        } catch (e: SerializationException) {
            warn("не закодировалось: ${e.message}")
        }
        return false
    }

    private fun writeAtomically(text: String) {
        val dir = file.absoluteFile.parentFile
        dir?.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun notifyChanged() {
        onChange?.invoke()
    }

    private fun warn(message: String) {
        // в JVM-тестах `Log` — заглушка без реализации
        try {
            Log.w(TAG, message)
        } catch (_: RuntimeException) {
            // без Android (JVM-тест) логировать некуда
        }
    }

    // endregion

    companion object {
        private const val TAG = "PlaylistStore"
        private const val ID_LENGTH = 16

        /** Один фоновый поток на запись: правки пишутся строго по порядку, главный поток диск не трогает. */
        private val defaultWriter: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "playlist-store-writer").apply { isDaemon = true }
        }
    }
}
