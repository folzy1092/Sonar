package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.min

// Сет-билдер (docs/PACK_2.md §1) — порт `ios/Sonar/Core/Blend/SetBuilder.swift`
// ↔ `windows/src/player/blend/set-builder.ts`; менять во всех местах и в тестах: алгоритм и веса — в обоих
// местах, общий пример — `windows/src/player/blend/set-builder.fixture.json` (порядок обязан совпасть).
// Порядок выбранных треков для DJ-сета: жадный поиск с просмотром на 2 шага, стоимость перехода = расстояние
// Camelot + разница темпа в % (с учётом ×2 / ×0,5) + отклонение энергии от кривой. Без анализа — в конец, как были.

enum class SetCurve(
    /** Ключ перевода. */
    val title: String,
) {
    FLAT("Ровно"),
    RISE("Разгон"),
    WAVE("Волна"),
    FALL("На спад"),
}

data class SetInput(
    val ref: String,
    /** null — анализа нет. */
    val bpm: Double?,
    /** 0…11 мажор, 12…23 минор, null — не знаем. */
    val key: Int?,
    /** ~LUFS; null — анализа нет. */
    val loudness: Double?,
)

data class SetRow(
    val ref: String,
    val bpm: Double?,
    val key: Int?,
    val analyzed: Boolean,
    /** Переход в этот трек из предыдущего — скачок по тональности или темпу. */
    val jump: Boolean,
)

data class SetResult(val rows: List<SetRow>, val jumps: Int, val analyzed: Int)

object SetBuilder {
    /** Больше стольких треков сет не собирает: анализ качает каждый трек (как ПК `SET_MAX`). */
    const val MAX_TRACKS = 100

    /** Цена шага по кругу Camelot. */
    const val W_KEY = 1.0

    /** Цена 1 % разницы темпа. */
    const val W_BPM = 0.25

    /** Цена отклонения энергии от кривой на всю шкалу 0…1. */
    const val W_ENERGY = 10.0

    /** Тональность одного из треков неизвестна — как два шага по кругу. */
    const val UNKNOWN_KEY_COST = 2

    /** Сколько лучших по первому шагу кандидатов смотрим на второй шаг. */
    const val LOOKAHEAD_WIDTH = 8

    /** Скачок: тональности дальше стольких шагов по кругу… */
    const val JUMP_KEY = 2

    /** …или темп разошёлся больше чем на столько процентов. */
    const val JUMP_BPM_PCT = 8.0

    /** Равные стоимости — по порядку во входе. */
    private const val EPS = 1e-9

    private class Item(val ref: String, val index: Int, val bpm: Double, val key: Int?, val energy: Double)

    /** Та же клетка и параллельная — 0, ±1 — 1, дальше — шагов по кругу (+1, если буква другая). null — не знаем. */
    fun camelotDistance(a: Int?, b: Int?): Int? {
        if (a == null || b == null) return null
        val ca = BlendCamelot.camelot(a)
        val cb = BlendCamelot.camelot(b)
        val step = BlendMath.mod(cb.num - ca.num, 12)
        val d = min(step, 12 - step)
        if (d == 0) return 0
        return if (ca.minor == cb.minor) d else d + 1
    }

    /** Разница темпа в %: половинный и двойной — один и тот же темп. */
    fun bpmDiffPct(a: Double, b: Double): Double {
        if (!(a > 0 && b > 0)) return 0.0
        var best = Double.POSITIVE_INFINITY
        for (f in doubleArrayOf(1.0, 2.0, 0.5)) {
            val x = a * f
            val pct = (abs(b - x) / x) * 100
            if (pct < best) best = pct
        }
        return best
    }

    /** Целевая энергия трека на месте i из n. lo / hi / mean — по энергиям треков сета. */
    fun curveTarget(curve: SetCurve, i: Int, n: Int, lo: Double, hi: Double, mean: Double): Double {
        val t = if (n > 1) i.toDouble() / (n - 1).toDouble() else 0.0
        return when (curve) {
            SetCurve.FLAT -> mean
            SetCurve.RISE -> lo + (hi - lo) * t
            SetCurve.FALL -> hi - (hi - lo) * t
            // треугольник: с низа к пику на середине и обратно (без cos — одинаково до бита на ПК и телефонах)
            SetCurve.WAVE -> lo + (hi - lo) * (if (t <= 0.5) 2 * t else 2 - 2 * t)
        }
    }

    private fun keyCost(a: Item, b: Item): Int = camelotDistance(a.key, b.key) ?: UNKNOWN_KEY_COST

    private fun stepCost(a: Item, b: Item, target: Double): Double =
        W_KEY * keyCost(a, b).toDouble() + W_BPM * bpmDiffPct(a.bpm, b.bpm) + W_ENERGY * abs(b.energy - target)

    private fun isJump(a: Item, b: Item): Boolean {
        val d = camelotDistance(a.key, b.key)
        if (d != null && d >= JUMP_KEY) return true
        return bpmDiffPct(a.bpm, b.bpm) > JUMP_BPM_PCT
    }

    /** Порядок сета. Вход — в порядке списка на экране; одинаковые ref — один раз. */
    fun build(input: List<SetInput>, curve: SetCurve): SetResult {
        val seen = HashSet<String>()
        val items = ArrayList<Item>()
        val without = ArrayList<SetRow>()
        for (x in input) {
            if (!seen.add(x.ref)) continue
            val bpm = x.bpm
            val loudness = x.loudness
            if (bpm == null || loudness == null) {
                without.add(SetRow(x.ref, null, null, analyzed = false, jump = false))
                continue
            }
            items.add(Item(x.ref, items.size, bpm, x.key, BlendParty.trackEnergy(loudness, bpm)))
        }
        val n = items.size
        if (n == 0) return SetResult(without, 0, 0)

        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (it in items) {
            lo = min(lo, it.energy)
            hi = kotlin.math.max(hi, it.energy)
            sum += it.energy
        }
        val mean = sum / n.toDouble()
        fun target(i: Int): Double = curveTarget(curve, i, n, lo, hi, mean)

        // старт — ближе всех к кривой в начале
        var first = items[0]
        for (it in items) {
            if (abs(it.energy - target(0)) < abs(first.energy - target(0)) - EPS) first = it
        }
        val order = ArrayList<Item>()
        order.add(first)
        var rest = items.filter { it.index != first.index }

        for (j in 1 until n) {
            val cur = order.last()
            val scored = rest
                .map { it to stepCost(cur, it, target(j)) }
                .sortedWith { x, y -> if (x.second != y.second) x.second.compareTo(y.second) else x.first.index.compareTo(y.first.index) }
                .take(LOOKAHEAD_WIDTH)
            var best = scored[0].first
            var bestTotal = Double.POSITIVE_INFINITY
            for ((c, s) in scored) {
                var ahead = 0.0
                if (rest.size > 1) {
                    ahead = Double.POSITIVE_INFINITY
                    for (d in rest) {
                        if (d.index != c.index) ahead = min(ahead, stepCost(c, d, target(j + 1)))
                    }
                }
                val total = s + ahead
                if (total < bestTotal - EPS) {
                    best = c
                    bestTotal = total
                }
            }
            order.add(best)
            rest = rest.filter { it.index != best.index }
        }

        var jumps = 0
        val rows = ArrayList<SetRow>()
        for ((i, it) in order.withIndex()) {
            val jump = i > 0 && isJump(order[i - 1], it)
            if (jump) jumps += 1
            rows.add(SetRow(it.ref, it.bpm, it.key, analyzed = true, jump = jump))
        }
        return SetResult(rows + without, jumps, n)
    }
}
