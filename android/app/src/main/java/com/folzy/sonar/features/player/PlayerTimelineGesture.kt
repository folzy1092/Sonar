package com.folzy.sonar.features.player

import kotlin.math.abs

/** Identity at pointer-down. The actual seek also validates it on the local or remote command path. */
internal data class PlayerTimelineSource(
    val trackRef: String,
    val durationMs: Long,
    val epoch: Long?,
    val queuePosition: Int? = null,
    val context: String? = null,
    val deviceId: String? = null,
)

/** One pointer, one frozen playback anchor, and at most one commit. No player commands during preview. */
internal class PlayerTimelineGesture(
    startMs: Long,
    private val durationMs: Long,
    private val widthPx: Float,
    private val downX: Float,
    private val downY: Float,
    private val touchSlop: Float,
    private val longPressMs: Long,
    private val pixelsPerDp: Float = 1f,
) {
    private enum class Mode { Undecided, Drag, Cancelled, Done }

    private var lastX = downX
    private var translated = 0.0
    private val available = pixelsPerDp.isFinite() && pixelsPerDp > 0 && durationMs > 0L && widthPx.isFinite() && widthPx > 0f
    private val anchorMs = startMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
    private var mode = if (available) Mode.Undecided else Mode.Cancelled

    val cancelled: Boolean get() = mode == Mode.Cancelled

    fun move(x: Float, y: Float): Long? {
        if (mode == Mode.Cancelled || mode == Mode.Done) return null
        if (!x.isFinite() || !y.isFinite()) {
            cancel()
            return null
        }
        val dx = x.toDouble() - downX
        val dy = y.toDouble() - downY
        if (mode == Mode.Undecided) {
            if (abs(dy) >= touchSlop && abs(dy) >= abs(dx)) {
                cancel()
                return null
            }
            if (abs(dx) <= touchSlop || abs(dx) <= abs(dy)) return null
            mode = Mode.Drag
        }
        // Масштаб действует только на новое движение. Возврат к полосе не меняет уже выбранное время.
        val distance = abs(dy) / pixelsPerDp
        val divisor = when {
            distance >= 76 -> 10.0
            distance >= 32 -> 4.0
            else -> 1.0
        }
        translated += (x.toDouble() - lastX) / divisor
        lastX = x
        return clamp(anchorMs + translated / widthPx * durationMs)
    }

    fun release(x: Float, y: Float, heldMs: Long): Long? {
        if (mode == Mode.Cancelled || mode == Mode.Done) return null
        val preview = move(x, y)
        if (mode == Mode.Cancelled) return null
        mode = Mode.Done
        return preview ?: if (heldMs < longPressMs) clamp(x.toDouble() / widthPx * durationMs) else null
    }

    fun cancel() {
        mode = Mode.Cancelled
    }

    private fun clamp(ms: Double): Long = ms.coerceIn(0.0, durationMs.toDouble()).toLong()
}
