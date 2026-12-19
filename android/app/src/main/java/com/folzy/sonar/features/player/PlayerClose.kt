package com.folzy.sonar.features.player

import kotlin.math.abs

/** Закрытие плеера смахиванием вниз: вниз дальше [CLOSE_DISTANCE_DP] и вертикаль сильнее горизонтали. */
object PlayerClose {
    const val CLOSE_DISTANCE_DP = 140f

    fun offsetAfter(current: Float, delta: Float): Float = (current + delta).coerceAtLeast(0f)

    fun shouldClose(dy: Float, dx: Float, threshold: Float, released: Boolean = true): Boolean =
        released && dy > threshold && abs(dy) > abs(dx)
}
