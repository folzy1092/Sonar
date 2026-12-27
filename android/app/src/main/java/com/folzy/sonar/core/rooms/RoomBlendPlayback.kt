package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Владение конкретной парой физических дек до смены очереди или передачи B. */
interface RoomOverlap {
    val lengthA: Long
    val lengthB: Long
    val valid: Boolean
    fun render(frame: RoomBlend.Frame)
    fun pause()
    fun promote(): Boolean
    fun close()
}

/** Один запрос источника на план, независимо от числа подтверждений остальных участников. */
internal class RoomBlendPlayback(
    private val scope: CoroutineScope,
    private val player: RoomPlayer,
    private val resolve: suspend (String) -> Track?,
    private val now: () -> Long,
    private val current: () -> Boolean,
    private val held: () -> Boolean,
    private val failed: (String) -> Boolean,
    private val ready: (Room, Boolean) -> Unit,
) {
    private var snapshot: Room? = null
    private var session: Job? = null
    private var pair: RoomOverlap? = null
    private var result: Boolean? = null

    val active: Boolean get() = snapshot?.blend?.stage == "armed" && pair?.valid == true

    fun stop() {
        snapshot = null
        session?.cancel()
        session = null
        pair?.close()
        pair = null
        result = null
    }

    fun pause() = pair?.pause()

    fun promote(next: Room): Boolean {
        val previous = snapshot ?: return false
        val p = previous.blend ?: return false
        val target = next.queue.getOrNull(next.pos) ?: return false
        if (!active || !current() || held() || !next.playing || previous.id != next.id ||
            target.entryId != p.b || previous.queue.getOrNull(previous.pos + 1)?.ref != target.ref ||
            RoomCore.anchorPosition(next, now()) < p.bIn + p.duration) return false
        if (pair?.promote() != true) return false
        pair = null
        stop()
        return true
    }

    fun follow(room: Room) {
        val p = room.blend
        if (p == null || p.stage != "preparing" && p.stage != "armed") return stop()
        val old = snapshot
        val same = old != null && old.id == room.id && old.blend?.id == p.id &&
            old.queue.getOrNull(old.pos) == room.queue.getOrNull(room.pos) &&
            old.queue.getOrNull(old.pos + 1) == room.queue.getOrNull(room.pos + 1) &&
            old.blend.copy(stage = p.stage, start = p.start, ready = p.ready) == p
        if (!same) stop()
        snapshot = room
        if (!p.matches(room, p.aEnd, p.bEnd) || !current()) return reject()
        if (same) {
            if (pair?.valid == false) return reject()
            if (p.stage == "preparing") result?.let { ready(room, it) }
            if (!room.playing) pause()
            return
        }
        session = scope.launch {
            val prepared = try {
                withTimeoutOrNull(15_000) {
                    val a = room.queue[room.pos].ref
                    val b = room.queue[room.pos + 1].ref
                    val track = resolve(b)?.takeIf { it.ref == b && it.available } ?: return@withTimeoutOrNull null
                    while (isActive && current() && (player.isOpening || player.local(room.id)?.ref != a)) {
                        if (failed(a)) return@withTimeoutOrNull null
                        delay(100)
                    }
                    if (!isActive || !current() || failed(a)) return@withTimeoutOrNull null
                    val job = coroutineContext[Job]!!
                    player.prepareBlend(room, track) { !job.isActive || !current() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (!isActive) {
                prepared?.close()
                return@launch
            }
            pair = prepared
            if (prepared == null) return@launch reject()
            while (isActive) {
                val live = snapshot ?: break
                val plan = live.blend ?: break
                if (!current() || !prepared.valid || !plan.matches(live, prepared.lengthA, prepared.lengthB)) {
                    reject()
                    break
                }
                if (result == null) {
                    result = true
                    if (plan.stage == "preparing") ready(live, true)
                }
                if (plan.stage == "armed") {
                    val frame = plan.frame(live, now(), prepared.lengthA, prepared.lengthB, held())
                    if (frame == null) return@launch reject()
                    prepared.render(frame)
                    // При личной паузе часы комнаты идут дальше. В самом стыке
                    // оставляем частый тик для возврата в точную фазу B.
                    delay(if (!live.playing || held() && frame.finished) 200 else (plan.aOut - frame.aMs).coerceIn(25, 200))
                } else delay(100)
            }
        }
    }

    private fun reject() {
        val room = snapshot ?: return
        pair?.close()
        pair = null
        result = false
        if (room.blend?.stage == "preparing") ready(room, false)
    }
}
