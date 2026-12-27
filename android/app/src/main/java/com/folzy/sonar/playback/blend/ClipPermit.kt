package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.playback.PlaybackState

/** Право на пробу принадлежит снимку в момент выбора, включая вхождение одинакового трека. */
internal class ClipPermit(private val source: PlaybackState, private val owner: Long) {
    fun allows(now: PlaybackState, generation: Long, remote: Boolean): Boolean =
        owner == generation && !remote && !source.isLoading && !source.isPlaying &&
            !now.isPlaying && !now.isLoading && !RoomContext.isRoom(now.context) &&
            source.context == now.context && source.accountGeneration == now.accountGeneration &&
            source.timelineEpoch == now.timelineEpoch && source.queueLayoutEpoch == now.queueLayoutEpoch &&
            source.pos == now.pos && source.current?.ref == now.current?.ref && source.positionMs == now.positionMs
}
