package com.folzy.sonar.features.player

import com.folzy.sonar.playback.SoundMath
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Жест «барабана» без Compose — порт `DrumRulerGesture.swift` (`ios/Sonar/DesignSystem/Components/`): по сдвигу пальца
// считает значение под ним. Пока палец на ленте, значение живёт только в [DrumRulerSession], наружу — одно применение
// при отпускании ([commit]). **Менять в обоих местах: iOS, Android** (на ПК — `components/Ruler.svelte`).

/** Жест в процессе: где началась лента и что сейчас под пальцем. */
data class DrumRulerSession(val start: Double, val current: Double)

/** Результат сдвига пальца: новая сессия и пересекло ли ленту среднее деление (на нём вибрация). */
data class DrumRulerMove(val session: DrumRulerSession, val crossedMedium: Boolean)

class DrumRulerGeometry(
    private val lower: Double,
    private val upper: Double,
    private val step: Double,
    /** Точек ленты на шаг. */
    private val spacing: Double,
    /** Среднее деление — каждые столько шагов. */
    private val medium: Int,
) {
    fun snapped(value: Double): Double = SoundMath.roundHalfAway(min(upper, max(lower, value)) / step) * step

    /** Целый номер деления — без накопления ошибки дробей (0.05 / 0.01 и т. п.). */
    private fun index(value: Double): Int = SoundMath.roundHalfAway(value / step).toInt()

    /** Лента прошла через среднее деление: пришла на него или проскочила за кадр. */
    fun crossedMedium(old: Double, new: Double): Boolean {
        val m = max(1, medium)
        val a = index(old)
        val b = index(new)
        return when {
            b > a -> Math.floorDiv(b, m) != Math.floorDiv(a, m)
            b < a -> Math.floorDiv(-b, m) != Math.floorDiv(-a, m)
            else -> false
        }
    }

    /**
     * Палец сдвинулся на [translation] точек от места касания. [value] — значение ленты в момент касания (берётся один раз,
     * на первом кадре жеста). `null` — значение под пальцем не изменилось, перерисовывать нечего.
     */
    fun move(session: DrumRulerSession?, value: Double, translation: Double): DrumRulerMove? {
        val start = session?.start ?: value
        val previous = session?.current ?: start
        val next = snapped(start - translation / spacing * step)
        if (abs(next - previous) < step / 2) {
            // первый кадр без сдвига: жест начался, показывать то же самое
            if (session != null) return null
            return DrumRulerMove(DrumRulerSession(start, start), crossedMedium = false)
        }
        return DrumRulerMove(DrumRulerSession(start, next), crossedMedium(previous, next))
    }

    /** Палец отпущен: значение для единственного применения. `null` — вернулся туда же, где начал. */
    fun commit(session: DrumRulerSession): Double? =
        if (abs(session.current - session.start) >= step / 2) session.current else null
}
