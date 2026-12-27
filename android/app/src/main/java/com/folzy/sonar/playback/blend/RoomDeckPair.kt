package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BLEND_OUTPUT_WAIT_SEC
import com.folzy.sonar.core.rooms.RoomBlend
import com.folzy.sonar.core.rooms.RoomOverlap
import kotlin.math.abs

/** Второй дек комнаты не участвует в личном планировщике Blend. Все вызовы на главном потоке. */
internal class RoomDeckPair(
    private val a: DeckPlayer,
    private val b: DeckPlayer,
    private val ref: String,
    private val usable: () -> Boolean,
    private val canRun: () -> Boolean,
    private val gain: () -> Float,
    private val seconds: () -> Double,
    private val release: (Boolean, Long) -> Unit,
) : RoomOverlap {
    private var closed = false
    private var started: Double? = null
    private var audible = false
    private var left = 1.0
    private var right = 0.0
    private var heard = 0L
    private var lastPosition: Long? = null

    override val lengthA get() = a.durationMs
    override val lengthB get() = b.durationMs
    override val valid get() = !closed && usable() && b.ref == ref

    fun refreshGain() {
        if (closed) return
        a.volume = (gain() * left).toFloat()
        b.volume = (gain() * right).toFloat()
    }

    override fun render(frame: RoomBlend.Frame) {
        if (!valid) return close()
        if (!frame.runB || !canRun()) return pause()
        val at = seconds()
        val first = started
        if (first == null) {
            started = at
            b.playForOverlap(ref, frame.bMs / 1000.0)
            return
        }
        if (!audible) {
            // Не уменьшаем громкость A до реального вывода B после последнего старта или seek.
            if (!b.overlapOutputReady(ref)) {
                if (at - first > BLEND_OUTPUT_WAIT_SEC) close()
                return
            }
            audible = true
        }
        if (!b.isPlaying || abs(b.positionMs - frame.bMs) > 350) {
            pause()
            return
        }
        lastPosition?.let { heard += (b.positionMs - it).coerceIn(0, 150) }
        lastPosition = b.positionMs
        left = frame.aGain
        right = frame.bGain
        refreshGain()
        b.unmuteOverlap()
    }

    override fun pause() {
        if (closed || started == null) return
        b.pause()
        started = null
        lastPosition = null
        audible = false
        left = 1.0
        right = 0.0
        refreshGain()
    }

    override fun promote(): Boolean {
        if (!valid || !audible || !b.isPlaying || !canRun()) return false
        closed = true
        b.volume = gain()
        release(true, heard)
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        b.pause()
        b.reset()
        a.volume = gain()
        release(false, 0)
    }
}
