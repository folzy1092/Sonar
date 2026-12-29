package com.folzy.sonar.app.root

import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.features.player.CoverSwipe
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.QueueMath
import kotlin.math.abs

internal fun miniSwipeHorizontal(dx: Float, dy: Float): Boolean = abs(dx) > abs(dy) * 1.2f

internal fun miniSwipeAccepted(dx: Float, dy: Float, threshold: Float): Boolean =
    abs(dx) >= threshold && miniSwipeHorizontal(dx, dy)

internal fun sameMiniSwipeEntry(a: MiniPlayerState, b: MiniPlayerState): Boolean =
    a.trackRef == b.trackRef && a.queuePosition == b.queuePosition && a.queueEpoch == b.queueEpoch

internal fun sameMiniSwipeAnchor(a: MiniPlayerState, b: MiniPlayerState): Boolean =
    sameMiniSwipeEntry(a, b) && a.timelineEpoch == b.timelineEpoch

/** Та же граница, что проверяется в onMiniGesture непосредственно перед командой. */
internal fun miniSwipeNeighbor(mini: MiniPlayerState, state: PlaybackState, liked: Set<String>, action: String): MiniPlayerState? {
    if (mini.trackRef == null || state.current?.ref != mini.trackRef || state.pos != mini.queuePosition ||
        state.timelineEpoch != mini.timelineEpoch || state.queueLayoutEpoch != mini.queueEpoch ||
        state.isRecap || RoomContext.isRoom(state.context)) return null
    val pos = when (action) {
        "next" -> QueueMath.nextPos(state.pos, state.queue.size, state.repeat, manual = true)
        "previous" -> (state.pos - 1).takeIf { state.pos in state.queue.indices }
        else -> null
    }?.takeIf { it != state.pos && it in state.queue.indices } ?: return null
    return miniPlayerState(state.copy(current = state.queue[pos], pos = pos, positionMs = 0), liked)
}

internal fun miniSwipeOffset(dx: Float, step: Float, free: Boolean): Float =
    if (step <= 0f) 0f else CoverSwipe.offset(dx, step, free).coerceIn(-step, step)
