package com.folzy.sonar.core.rooms

import kotlin.math.abs
import kotlin.math.floor

// Синхронизация слушателя с якорем комнаты (docs/ROOMS.md §2) — порт iPhone `ios/Sonar/Core/Rooms/RoomSync.swift`
// и ПК `windows/src/lib/rooms/room-sync.ts`: смещение часов по пингам и решение «ничего / подстроить скорость /
// перемотать». Только числа, без плеера. Правила менять во всех трёх местах.

/** Один пинг: [sent] и [received] — наши часы, [server] — часы сервера в момент ответа (мс). */
data class ClockSample(val sent: Long, val server: Long, val received: Long)

/**
 * [offset] — прибавить к нашим часам, чтобы получить часы сервера.
 * [rtt] — RTT лучшего пинга: ошибка оценки не больше половины.
 */
data class ClockEstimate(val offset: Long, val rtt: Long)

sealed interface SyncAction {
    data class None(val drift: Long) : SyncAction
    data class Nudge(val rate: Double, val drift: Long) : SyncAction
    data class Seek(val position: Long, val drift: Long) : SyncAction
    data class Wait(val startIn: Long) : SyncAction
}

object RoomSync {
    const val CLOCK_SAMPLES = 5
    const val OK_MS = 250L
    const val NUDGE_MAX_MS = 2000L

    /** ±3 %: на слух почти не заметно. */
    const val RATE = 0.03

    /** Пинг с минимальным RTT, сервер ответил посередине пути. Пусто или все кривые — null. */
    fun clockOffset(samples: List<ClockSample>): ClockEstimate? {
        val best = samples.filter { it.received >= it.sent }.minByOrNull { it.received - it.sent } ?: return null
        val rtt = best.received - best.sent
        val offset = roundHalfAwayFromZero(best.server.toDouble() - (best.sent.toDouble() + rtt.toDouble() / 2))
        return ClockEstimate(offset = offset, rtt = rtt)
    }

    fun serverTime(localNow: Long, clock: ClockEstimate?): Long = localNow + (clock?.offset ?: 0)

    /** Что сделать слушателю; `drift` > 0 — мы отстаём, < 0 — убежали вперёд. */
    fun action(playing: Boolean, anchor: RoomAnchor, localPosition: Long, serverNow: Long): SyncAction {
        if (playing && anchor.serverTs > serverNow) return SyncAction.Wait(startIn = anchor.serverTs - serverNow)
        val target = RoomCore.anchorPosition(playing = playing, anchor = anchor, serverNow = serverNow)
        val drift = target - localPosition
        if (abs(drift) < OK_MS) return SyncAction.None(drift = drift)
        if (!playing || abs(drift) > NUDGE_MAX_MS) return SyncAction.Seek(position = target, drift = drift)
        return SyncAction.Nudge(rate = if (drift > 0) 1 + RATE else 1 - RATE, drift = drift)
    }

    fun action(room: Room, localPosition: Long, serverNow: Long): SyncAction =
        action(playing = room.playing, anchor = room.anchor, localPosition = localPosition, serverNow = serverNow)

    /** За сколько мс подстройка скоростью закроет расхождение. */
    fun nudgeDuration(drift: Long, rate: Double = RATE): Long =
        roundHalfAwayFromZero(abs(drift).toDouble() / rate)

    /** Как `rounded()` в Swift и `Math.round` для положительных: .5 — от нуля. */
    private fun roundHalfAwayFromZero(x: Double): Long =
        if (x < 0) -floor(-x + 0.5).toLong() else floor(x + 0.5).toLong()
}
