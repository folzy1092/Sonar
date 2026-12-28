package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistSelection
import com.folzy.sonar.core.storage.PlaylistStore
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** Два старта одной строки — разные места в очереди. Поколение процесса в снимок не пишется. */
@Serializable
data class PlaylistOrigin(
    val playlistId: String,
    val itemId: String,
    val revision: Long,
    val queueId: String = UUID.randomUUID().toString(),
    @Transient val generation: Long? = null,
)

/** Только отложенные ID из исходной выборки. Не возвращаем строки, убранные вручную из «Далее». */
@Serializable
data class PlaylistTail(val playlistId: String, val pending: Set<String>, val mixed: Boolean)

internal fun PlaylistSelection.origin(index: Int): PlaylistOrigin? =
    if (list.owner != null || list.isCollab) null
    else PlaylistOrigin(list.id, access.ids[index], list.updatedAt, generation = owner)

internal fun PlaylistSelection.queueOrigins(
    selected: List<Int>, visible: List<Int>, mixed: Boolean = false,
): QueueOrigins {
    if (list.owner != null || list.isCollab) return QueueOrigins()
    val run = UUID.randomUUID()
    val entries = selected.mapIndexed { i, saved ->
        i to PlaylistOrigin(list.id, access.ids[saved], list.updatedAt, "$run:$i", owner)
    }.toMap()
    val pending = visible.filterNot(access::allowsIndex).mapTo(linkedSetOf(), access.ids::get)
    return QueueOrigins(playlists = entries, tail = PlaylistTail(list.id, pending, mixed))
}

/** Право проверяется по сохранённому рангу. ref лишь подтверждает, что ID не присвоен другой песне. */
internal class QueuePlaylist(val selection: PlaylistSelection) {
    private val ranks = selection.access.ids.withIndex().associate { it.value to it.index }
    fun rank(id: String) = ranks[id]
    fun matches(origin: PlaylistOrigin, track: Track, allowed: Boolean): Boolean {
        val i = rank(origin.itemId) ?: return false
        return selection.access.allowsIndex(i) == allowed && selection.list.tracks[i].ref == track.ref
    }
}

internal class QueueLibrary(
    private val store: PlaylistStore,
    val offline: Boolean,
    val available: (String) -> Boolean,
) {
    val generation = store.ownerGeneration()
    val limited = store.limited()
    private val version = store.selectionRevision.value
    private val lists = store.playlists.value
    private val byId = mutableMapOf<String, QueuePlaylist?>()

    fun current() = lists === store.playlists.value && version == store.selectionRevision.value &&
        generation == store.ownerGeneration() && limited == store.limited()

    fun playlist(id: String): QueuePlaylist? {
        if (id !in byId) byId[id] = lists.firstOrNull { it.id == id && it.owner == null && !it.isCollab }
            ?.let { QueuePlaylist(store.selection(it, generation, offline)) }
        return byId[id]
    }

    fun allows(origin: PlaylistOrigin, track: Track): Boolean =
        (origin.generation == null || origin.generation == generation) &&
            (!limited || playlist(origin.playlistId)?.matches(origin, track, allowed = true) == true)
}

internal data class CheckedQueue(
    val queue: QueueModel<Track>,
    val currentRemoved: Boolean = false,
    val finishing: String? = null,
)

/** В одной транзакции пересчитываем и items, и порядок игры. Позицию сохраняем по вхождению.
 * Исключение для уже звучащего A живёт лишь в сервисе, снимок не даёт права на повторный запуск. */
internal fun QueueModel<Track>.checked(library: QueueLibrary, sounding: String?, shuffle: Boolean): CheckedQueue {
    val source = origins.playlists
    val staleOwner = source.values.any { it.generation != null && it.generation != library.generation }
    // При обычном входе гость передаёт очередь аккаунту. Сброс при выходе ведёт сам сервис.
    if (!library.limited && (staleOwner || origins.tail?.pending.isNullOrEmpty())) return CheckedQueue(this)
    val tail = origins.tail.takeUnless { staleOwner }
    if (source.isEmpty() && tail == null) return CheckedQueue(this)
    val current = order.getOrNull(pos)
    val gone = hashSetOf<Int>()
    var finishing: String? = null
    val pending = tail?.pending.orEmpty().toMutableSet()
    for ((i, origin) in source) {
        if (library.allows(origin, items[i])) continue
        if (origin.playlistId == tail?.playlistId && i !in origins.manual) pending.add(origin.itemId)
        if (current == i && sounding == origin.queueId && !staleOwner &&
            library.playlist(origin.playlistId)?.matches(origin, items[i], allowed = false) == true
        ) finishing = sounding else gone.add(i)
    }
    val removed = current in gone
    val before = order.take(pos).count { it !in gone }
    var after = withoutUpcoming(gone)
    if (tail == null && origins.tail != null) after = after.copy(origins = after.origins.copy(tail = null))
    val retainedCurrent = after.order.getOrNull(before).takeUnless { removed }
    val list = tail?.takeIf { pending.isNotEmpty() }?.let { library.playlist(it.playlistId) }
    if (list != null) {
        val selection = list.selection
        val existing = after.origins.playlists.filterKeys { it !in after.origins.manual }.values.mapTo(hashSetOf()) { it.itemId }
        val additions = selection.access.ids.mapIndexedNotNull { i, id ->
            if (id !in pending || !selection.access.allowsIndex(i)) return@mapIndexedNotNull null
            pending.remove(id)
            if (id in existing || library.offline && !library.available(selection.list.tracks[i].ref)) null else i
        }
        if (additions.isNotEmpty()) {
            val rows = if (shuffle || tail.mixed) additions.shuffled() else additions
            val entries = rows.mapIndexed { offset, row -> (after.items.size + offset) to checkNotNull(selection.origin(row)) }.toMap()
            // Восстановленное в начале списка вхождение не должно попасть в конец «Далее».
            // Уже переставленные вручную записи не сортируем, добавляем только открывшиеся.
            val last = after.order.indexOfLast { it !in after.origins.manual && it in after.origins.playlists }
            val merged = buildList {
                var next = 0
                fun appendUntil(rank: Int) {
                    while (next < rows.size && rows[next] < rank) add(after.items.size + next++)
                }
                if (last < 0) appendUntil(Int.MAX_VALUE)
                after.order.forEachIndexed { at, i ->
                    if (!shuffle && !tail.mixed && i !in after.origins.manual) {
                        after.origins.playlists[i]?.itemId?.let(list::rank)?.let(::appendUntil)
                    }
                    add(i)
                    if (at == last) appendUntil(Int.MAX_VALUE)
                }
            }
            after = after.copy(
                items = after.items + rows.map(selection.list.tracks::get),
                order = merged,
                origins = after.origins.copy(playlists = after.origins.playlists + entries),
            )
        }
    }
    if (tail != null && tail.pending != pending) after = after.copy(origins = after.origins.copy(tail = tail.copy(pending = pending)))
    val position = retainedCurrent?.let(after.order::indexOf) ?: before.coerceAtMost(after.order.lastIndex).coerceAtLeast(0)
    if (position != after.pos) after = after.copy(pos = position)
    return CheckedQueue(after, removed, finishing)
}
