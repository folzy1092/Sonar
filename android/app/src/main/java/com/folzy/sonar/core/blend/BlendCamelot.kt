package com.folzy.sonar.core.blend

import kotlin.math.abs

// Тональности для сведения (docs/BLEND.md §7.4) — порт `ios/Sonar/Core/Blend/BlendCamelot.swift`
// ↔ `windows/src/player/blend/camelot.ts`; менять во всех местах и в тестах. Круг Camelot, совместимость двух
// тональностей и сдвиг тона входящего трека, при котором они станут совместимы. Тональность — как в анализе:
// 0…11 мажор (до = 0), 12…23 минор (ля минор = 21), null — не знаем.
//
// Связанная скорость (тон едет вместе со скоростью) сама сдвигает тон на 12·log2(rate) — дробно. Поэтому всё
// считается в полутонах с дробью: «совместимо без сдвига» — если до совместимой тональности не больше четверти тона.

data class CamelotKey(
    /** 1…12. */
    val num: Int,
    /** A — минор, B — мажор. */
    val minor: Boolean,
)

data class CamelotMatch(
    /** 0…1; тональность одного из треков неизвестна — 0.5. */
    val score: Double,
    /** Сдвиг тона B на время перехода, полутонов (−2…+2). */
    val shift: Double,
    /** Обе тональности известны, а совместить не вышло: долгое наложение — каша. */
    val clash: Boolean,
)

object BlendCamelot {
    /** Сдвиг тона входящего трека на время перехода — не больше, полутонов (решение владельца 8). */
    const val MAX_SHIFT = 2.0

    /** До совместимой тональности ближе — сдвиг не нужен, полутонов. */
    const val IN_TUNE = 0.25

    /** Энергичный буст (+2 по кругу) — совместим, но слабее. */
    const val BOOST_SCORE = 0.6

    /** Тональность одного из треков неизвестна. */
    const val UNKNOWN_SCORE = 0.5

    /** До мажор = 8B, ля минор = 8A; шаг квинтой вверх — +1 по кругу. */
    fun camelot(key: Int): CamelotKey {
        val minor = key >= 12
        val tonic = BlendMath.mod(key, 12)
        val major = if (minor) tonic + 3 else tonic // параллельный по Camelot = относительный мажор
        return CamelotKey(BlendMath.mod(major * 7 + 7, 12) + 1, minor)
    }

    /** «8B», «5A» — для отладки и подсказок. */
    fun name(key: Int?): String {
        if (key == null) return "—"
        val c = camelot(key)
        return "${c.num}${if (c.minor) "A" else "B"}"
    }

    /** Совместимость B после A, 0…1: та же клетка и ±1 по кругу, мажор ↔ минор с тем же номером — 1; +2 — 0.6. */
    fun compat(a: Int, b: Int): Double {
        val ca = camelot(a)
        val cb = camelot(b)
        val step = BlendMath.mod(cb.num - ca.num, 12)
        if (ca.minor != cb.minor) return if (step == 0) 1.0 else 0.0
        if (step == 0 || step == 1 || step == 11) return 1.0
        return if (step == 2) BOOST_SCORE else 0.0
    }

    private class Target(val interval: Int, val minorB: Boolean, val score: Double)

    /** Интервал от тоники A до тоники B (0…11) и лад B, при которых B совместим с A. */
    private fun compatibleTargets(a: Int): List<Target> {
        val tonicA = BlendMath.mod(a, 12)
        return listOf(false, true).flatMap { minorB ->
            (0 until 12).mapNotNull { interval ->
                val b = BlendMath.mod(tonicA + interval, 12) + (if (minorB) 12 else 0)
                val score = compat(a, b)
                if (score > 0) Target(interval, minorB, score) else null
            }
        }
    }

    /** Ближайший к 0 представитель x по модулю 12: −6…+6. */
    private fun nearest(x: Double): Double = BlendMath.mod(x + 6, 12.0) - 6

    /**
     * Насколько B совместим с A и какой сдвиг тона B это даёт (§7.4).
     * [driftA], [driftB] — сдвиг тона A и B от связанной скорости, полутонов (12·log2(rate); 0 — тон сохраняется).
     * [allowShift] — `audio.blend_key`: можно сдвигать тон B.
     */
    fun keyMatch(
        a: Int?,
        b: Int?,
        driftA: Double = 0.0,
        driftB: Double = 0.0,
        allowShift: Boolean,
    ): CamelotMatch {
        if (a == null || b == null) return CamelotMatch(UNKNOWN_SCORE, 0.0, false)
        val minorB = b >= 12
        // где сейчас тоника B относительно тоники A, с дробью от скоростей
        val actual = BlendMath.mod(b, 12).toDouble() + driftB - (BlendMath.mod(a, 12).toDouble() + driftA)
        var best = CamelotMatch(0.0, 0.0, true)
        for (t in compatibleTargets(a)) {
            if (t.minorB != minorB) continue
            val need = nearest(t.interval.toDouble() - actual)
            val inTune = abs(need) <= IN_TUNE
            if (!inTune && (!allowShift || abs(need) > MAX_SHIFT)) continue
            val shift = if (inTune) 0.0 else BlendMath.jsRound(need * 100) / 100
            val better = t.score > best.score || (t.score == best.score && abs(shift) < abs(best.shift))
            if (better) best = CamelotMatch(t.score, shift, false)
        }
        return best
    }
}
