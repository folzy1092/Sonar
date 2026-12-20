package com.folzy.sonar.features.player

/** A single-pointer tap with no double-tap timer. Leaving slop or losing ownership is terminal. */
internal class CoverTapGesture(
    private val touchSlop: Float,
    private val longPressMs: Long,
) {
    private var active = true

    fun move(dx: Float, dy: Float, heldMs: Long, interrupted: Boolean = false): Boolean {
        if (interrupted || heldMs !in 0L until longPressMs || !dx.isFinite() || !dy.isFinite() ||
            dx * dx + dy * dy > touchSlop * touchSlop
        ) active = false
        return active
    }

    /** True at most once, synchronously on the actual UP. */
    fun release(dx: Float, dy: Float, heldMs: Long, interrupted: Boolean = false): Boolean {
        val accepted = move(dx, dy, heldMs, interrupted)
        active = false
        return accepted
    }

    fun cancel() {
        active = false
    }
}
