package com.folzy.sonar.features.player

/** Жест закрытия плеера остаётся у вертикальной поверхности, даже если обе оси прошли порог за один кадр. */
internal fun coverHorizontal(dx: Float, dy: Float): Boolean =
    dx.isFinite() && dy.isFinite() && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.2f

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

/** Неназначенные мультитапы не задерживают обычное нажатие. Один жест — одно действие. */
internal class CoverTapSequence(private val single: Boolean, private val double: String, private val triple: String) {
    val enabled = single || double != "off" || triple != "off"
    private var count = 0
    fun release(): String? {
        count++
        return when {
            count == 1 && (double != "off" || triple != "off") -> null
            count == 2 && triple != "off" -> null
            else -> finish()
        }
    }
    fun finish(): String {
        val result = when (count) {
            1 -> if (single) "toggle" else "off"
            2 -> double
            3 -> triple
            else -> "off"
        }
        cancel()
        return result
    }
    fun cancel() { count = 0 }
}
