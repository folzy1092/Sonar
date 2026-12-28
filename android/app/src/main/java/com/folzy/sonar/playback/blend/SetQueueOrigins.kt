package com.folzy.sonar.playback.blend

import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.playback.QueueOrigins
import java.util.UUID

internal fun setQueueOrigins(source: SetList?, slots: List<Int>, replaced: Int?, personal: Boolean = true): QueueOrigins {
    val session = UUID.randomUUID().toString()
    val playlist = source?.id?.takeIf { source.kind == "playlist" && personal }
    val origins = if (playlist == null) emptyMap() else slots.mapIndexedNotNull { position, slot ->
        val item = requireNotNull(source).itemIds.getOrNull(slot)?.takeUnless { slot == replaced }
        item?.let { position to PlaylistOrigin(playlist, it, 0, "$session:$position") }
    }.toMap()
    return QueueOrigins(playlists = origins, setRows = slots.indices.toSet())
}
