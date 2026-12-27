package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track

internal enum class QueuePlacement { Next, Album, Manual }

/** Номера исходных вхождений, включая повторы. Смотрим только до конца текущего прохода.
 * После принятия второй деки ближайшая редактируемая строка находится уже за ней. */
internal fun QueueModel<Track>.plannedSlot(action: QueuePlacement, keepHead: Boolean): Int? {
    val index = order.getOrNull(pos) ?: return null
    val first = minOf(order.size, pos + if (keepHead) 2 else 1)
    if (action == QueuePlacement.Next) return first
    if (action == QueuePlacement.Manual) {
        val last = order.indexOfLast { it in origins.manual }
        return if (last > pos) maxOf(first, last + 1) else null
    }
    val song = items[index]
    val album = song.album?.ref?.takeIf { it.isNotBlank() }
    val from = origins.albums[index]?.takeIf { it.matches(song) }?.album
    if (album == null && from == null) return null
    var at = first
    for (p in pos + 1 until order.size) {
        val row = order[p]
        if (row in origins.manual) continue
        if (row in origins.automatic) break
        val next = items[row]
        val same = album != null && next.album?.ref == album ||
            from != null && origins.albums[row]?.takeIf { it.matches(next) }?.album == from
        if (!same) break
        at = maxOf(first, p + 1)
    }
    return at
}

internal fun QueueModel<Track>.planned(
    track: Track, action: QueuePlacement, keepHead: Boolean, source: PlaylistOrigin?,
): QueueModel<Track> {
    val slot = plannedSlot(action, keepHead) ?: return this
    return enqueue(track, next = false, source).copy(order = order.toMutableList().apply { add(slot, items.size) })
}

internal fun PlaybackState.canPlace(action: QueuePlacement): Boolean =
    current != null && !isRecap && !com.folzy.sonar.core.rooms.RoomContext.isRoom(context) &&
        QueueModel(queue, queue.indices.toList(), pos, queueOrigins).plannedSlot(action, keepPartyHead) != null
