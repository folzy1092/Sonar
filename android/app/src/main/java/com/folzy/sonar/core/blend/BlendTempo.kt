package com.folzy.sonar.core.blend

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.sqrt

// Темп, сетка долей и «раз» такта для сведения (docs/BLEND.md §4.3, пп. 2–5) — порт
// `ios/Sonar/Core/Blend/BlendTempo.swift` ↔ `windows/src/player/blend/tempo.ts`; менять во всех местах.
//
// Огибающая атак — сумма потоков полос (каждая к своему среднему, верх вполовину), сглаженная и без
// скользящего среднего. Темп: автокорреляция в 60–200 BPM с гауссом вокруг 120 по октавам, затем
// уточнение перебором темпа и фазы по самой огибающей (точнее, чем лаг в кадр ~23 мс). Против ошибки
// «вдвое медленнее»: если между долями атак почти столько же, сколько на долях, — темп удваиваем.

/** Сетка долей трека. */
data class BlendGrid(
    val bpm: Double,
    val bpmConf: Double,
    val beatMs: Double,
    val firstBeatMs: Double,
    val gridStable: Boolean,
) {
    /** Время доли `k` сетки. */
    fun beatTime(k: Int): Double = firstBeatMs + k.toDouble() * beatMs
}

/** Лучшая фаза сетки (мс) и средняя огибающая в её точках. */
data class GridPhase(val phase: Double, val score: Double)

object BlendTempo {
    const val BPM_MIN = 60.0
    const val BPM_MAX = 200.0

    /** Итоговый темп приводится сюда (§4.3). */
    const val BPM_NORM_MIN = 70.0
    const val BPM_NORM_MAX = 180.0
    const val PRIOR_BPM = 120.0

    /** Ширина гаусса по октавам. */
    const val PRIOR_OCTAVES = 1.0

    /** Перебор фазы с таким шагом, мс. */
    const val PHASE_STEP_MS = 5.0

    /** Сетки третей расходятся больше — сетка «плывёт». */
    const val DRIFT_MAX_MS = 40.0

    /** Атаки между долями не слабее этой доли атак на долях — темп вдвое быстрее. */
    const val DOUBLE_RATIO = 0.8

    /** Треть с атаками слабее этой доли лучшей в сверке дрейфа не участвует (пауза, тишина). */
    const val DRIFT_MIN_SCORE = 0.3
    const val HIGH_WEIGHT = 0.5

    /** Окно скользящего среднего огибающей, кадров в каждую сторону (~0.4 с). */
    const val MEAN_RADIUS = 9

    /** Уточнение темпа: грубо ±3 % шагом 0.1, затем ±0.15 шагом 0.01. */
    const val COARSE_SPAN = 0.03
    const val FINE_SPAN = 0.15

    private fun meanOf(a: FloatArray): Double {
        var s = 0.0
        for (v in a) s += v.toDouble()
        return if (a.isEmpty()) 0.0 else s / a.size
    }

    /** Сумма полос (каждая к своему среднему) → сглаживание → минус скользящее среднее, не ниже нуля. */
    private fun envelope(bands: List<Pair<FloatArray, Double>>): FloatArray {
        val n = bands[0].first.size
        val raw = FloatArray(n)
        for ((band, weight) in bands) {
            val mean = meanOf(band)
            val m = if (mean == 0.0) 1.0 else mean
            for (i in 0 until n) raw[i] = (raw[i].toDouble() + (weight * band[i].toDouble()) / m).toFloat()
        }
        val smooth = FloatArray(n)
        for (i in 0 until n) {
            val left = (if (i > 0) raw[i - 1] else raw[i]).toDouble()
            val right = (if (i + 1 < n) raw[i + 1] else raw[i]).toDouble()
            smooth[i] = (0.25 * left + 0.5 * raw[i].toDouble() + 0.25 * right).toFloat()
        }
        val out = FloatArray(n)
        var acc = 0.0
        var lo = 0
        var hi = -1
        for (i in 0 until n) {
            while (hi < minOf(n - 1, i + MEAN_RADIUS)) {
                hi += 1
                acc += smooth[hi].toDouble()
            }
            while (lo < i - MEAN_RADIUS) {
                acc -= smooth[lo].toDouble()
                lo += 1
            }
            out[i] = maxOf(0.0, smooth[i].toDouble() - acc / (hi - lo + 1).toDouble()).toFloat()
        }
        return out
    }

    fun onsetEnvelope(f: BlendFrames): FloatArray =
        envelope(listOf(f.fluxLow to 1.0, f.fluxMid to 1.0, f.fluxHigh to HIGH_WEIGHT))

    /** Без верха: тарелки и хэты между долями не должны удваивать темп. */
    fun bodyEnvelope(f: BlendFrames): FloatArray =
        envelope(listOf(f.fluxLow to 1.0, f.fluxMid to 1.0))

    /** Значение огибающей в момент `ms` (линейно между кадрами). */
    fun envAt(env: FloatArray, ms: Double): Double {
        val p = BlendFeatures.frameAt(ms)
        if (p < 0 || p > (env.size - 1).toDouble()) return 0.0
        val fi = floor(p)
        val i = fi.toInt()
        val frac = p - fi
        return if (i + 1 < env.size) env[i].toDouble() * (1 - frac) + env[i + 1].toDouble() * frac else env[i].toDouble()
    }

    /** Средняя огибающая в точках сетки `phase + k·beat` внутри [from, to). */
    private fun gridScore(env: FloatArray, beat: Double, phase: Double, from: Double, to: Double): Double {
        var k = ceil((from - phase) / beat)
        var s = 0.0
        var n = 0
        var t = phase + k * beat
        while (t < to) {
            s += envAt(env, t)
            n += 1
            k += 1
            t = phase + k * beat
        }
        return if (n > 0) s / n else 0.0
    }

    /** Лучшая фаза (0…beat) для длины доли на отрезке. */
    fun bestPhase(env: FloatArray, beat: Double, from: Double, to: Double): GridPhase {
        var best = GridPhase(0.0, -1.0)
        var phase = 0.0
        while (phase < beat) {
            val score = gridScore(env, beat, phase, from, to)
            if (score > best.score) best = GridPhase(phase, score)
            phase += PHASE_STEP_MS
        }
        return best
    }

    private class Rough(val bpm: Double, val conf: Double)

    /** Грубый темп по автокорреляции с гауссом вокруг 120 BPM. */
    private fun roughTempo(env: FloatArray): Rough {
        val frameMs = BlendFeatures.FRAME_MS
        val lagMin = floor(60000 / BPM_MAX / frameMs).toInt()
        val lagMax = ceil(60000 / BPM_MIN / frameMs).toInt()
        val acf = FloatArray(lagMax + 2)
        for (lag in (lagMin - 1)..(lagMax + 1)) {
            var s = 0.0
            var i = 0
            while (i + lag < env.size) {
                s += env[i].toDouble() * env[i + lag].toDouble()
                i += 1
            }
            acf[lag] = (s / maxOf(1, env.size - lag).toDouble()).toFloat()
        }
        fun weighted(lag: Int): Double {
            val octaves = log2(60000 / (lag.toDouble() * frameMs) / PRIOR_BPM) / PRIOR_OCTAVES
            return acf[lag].toDouble() * exp(-0.5 * octaves * octaves)
        }
        var best = lagMin
        var sum = 0.0
        for (lag in lagMin..lagMax) {
            sum += acf[lag].toDouble()
            if (weighted(lag) > weighted(best)) best = lag
        }
        val a = weighted(best - 1)
        val b = weighted(best)
        val c = weighted(best + 1)
        val bend = a - 2 * b + c
        val shift = if (bend < 0) maxOf(-0.5, minOf(0.5, (0.5 * (a - c)) / bend)) else 0.0
        val mean = sum / (lagMax - lagMin + 1).toDouble()
        val top = acf[best].toDouble()
        val conf = if (top > 0) maxOf(0.0, minOf(1.0, (top - mean) / top)) else 0.0
        return Rough(60000 / ((best.toDouble() + shift) * frameMs), conf)
    }

    private class Refined(val bpm: Double, val phase: Double, val score: Double)

    /** Уточнение темпа перебором темпа и фазы по огибающей. */
    private fun refineTempo(env: FloatArray, rough: Double, from: Double, to: Double, checkActive: () -> Unit): Refined {
        fun search(lo: Double, hi: Double, step: Double): Refined {
            var best = Refined(rough, 0.0, -1.0)
            var i = 0.0
            while (lo + i * step <= hi + 1e-9) {
                checkActive()
                val bpm = lo + i * step
                val found = bestPhase(env, 60000 / bpm, from, to)
                if (found.score > best.score) best = Refined(bpm, found.phase, found.score)
                i += 1
            }
            return best
        }
        val coarse = search(rough * (1 - COARSE_SPAN), rough * (1 + COARSE_SPAN), 0.1)
        return search(coarse.bpm - FINE_SPAN, coarse.bpm + FINE_SPAN, 0.01)
    }

    /** Расстояние от `t` до ближайшей доли сетки (`phase`, `beat`), мс. */
    private fun offGrid(t: Double, phase: Double, beat: Double): Double {
        val d = (((t - phase) % beat) + beat) % beat
        return minOf(d, beat - d)
    }

    private class Part(val a: Double, val b: Double, val bpm: Double, val phase: Double, val score: Double)

    /**
     * Своя сетка каждой трети (темп и фаза подобраны заново) на краях трети расходится с общей больше
     * 40 мс — темп не постоянный. Трети без атак (пауза, тишина) не в счёт.
     */
    private fun driftOk(env: FloatArray, bpm: Double, phase: Double, from: Double, to: Double, checkActive: () -> Unit): Boolean {
        val beat = 60000 / bpm
        val third = (to - from) / 3
        val parts = (0 until 3).map { i ->
            val a = from + i.toDouble() * third
            val b = from + (i + 1).toDouble() * third
            val r = refineTempo(env, bpm, a, b, checkActive)
            Part(a, b, r.bpm, r.phase, r.score)
        }
        val top = parts.maxOf { it.score }
        for (p in parts) {
            if (p.score < DRIFT_MIN_SCORE * top) continue
            val local = 60000 / p.bpm
            for (t in doubleArrayOf(p.a, p.b)) {
                val nearest = p.phase + BlendMath.jsRound((t - p.phase) / local) * local
                if (offGrid(nearest, phase, beat) > DRIFT_MAX_MS) return false
            }
        }
        return true
    }

    /** Темп и сетка долей на отрезке без тишины. */
    fun grid(f: BlendFrames, startMs: Double, endMs: Double, checkActive: () -> Unit = {}): BlendGrid {
        val env = onsetEnvelope(f)
        val rough = roughTempo(env)
        val refined = refineTempo(env, rough.bpm, startMs, endMs, checkActive)
        var bpm = refined.bpm
        var phase = refined.phase
        val body = bodyEnvelope(f)
        val beat0 = 60000 / bpm
        val on = gridScore(body, beat0, phase, startMs, endMs)
        val off = gridScore(body, beat0, phase + beat0 / 2, startMs, endMs)
        if (bpm * 2 <= BPM_NORM_MAX && on > 0 && off >= DOUBLE_RATIO * on) bpm *= 2
        while (bpm < BPM_NORM_MIN) bpm *= 2
        while (bpm > BPM_NORM_MAX) bpm /= 2
        val beatMs = 60000 / bpm
        phase %= beatMs
        val k = ceil((startMs - beatMs / 2 - phase) / beatMs)
        return BlendGrid(
            bpm = bpm,
            bpmConf = rough.conf,
            beatMs = beatMs,
            firstBeatMs = phase + k * beatMs,
            gridStable = driftOk(env, bpm, phase, startMs, endMs, checkActive),
        )
    }

    // MARK: «Раз» такта

    fun cosineDistance(a: FloatArray, b: FloatArray): Double {
        var ab = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            ab += x * y
            aa += x * x
            bb += y * y
        }
        return if (aa > 0 && bb > 0) 1 - ab / sqrt(aa * bb) else 0.0
    }

    /** Сумма хромы кадров в [from, to) мс. */
    fun chromaBetween(f: BlendFrames, from: Double, to: Double): FloatArray {
        val out = FloatArray(12)
        val a = maxOf(0, BlendMath.jsRoundInt(BlendFeatures.frameAt(from)))
        val b = minOf(f.count, BlendMath.jsRoundInt(BlendFeatures.frameAt(to)))
        for (i in a until b) {
            for (c in 0 until 12) out[c] = (out[c].toDouble() + f.chroma[i * 12 + c].toDouble()).toFloat()
        }
        return out
    }

    private fun normalize(xs: List<Double>): List<Double> {
        val m = xs.sum() / maxOf(1, xs.size).toDouble()
        return if (m > 0) xs.map { it / m } else xs.map { 0.0 }
    }

    /** Какая доля сетки (0…3) — «раз»: максимум атак низа и смены гармонии. */
    fun downbeat(f: BlendFrames, grid: BlendGrid, endMs: Double): Int {
        val lows = ArrayList<Double>()
        val changes = ArrayList<Double>()
        // До первой доли — обычно тишина: сравнение с ней дало бы выброс «смены гармонии» на доле 0.
        var prev: FloatArray? = null
        var k = 0
        while (grid.beatTime(k) < endMs) {
            val t = grid.beatTime(k)
            val p = BlendMath.jsRoundInt(BlendFeatures.frameAt(t))
            var peak = 0.0
            for (i in maxOf(0, p - 1)..minOf(f.count - 1, p + 1)) {
                peak = maxOf(peak, f.fluxLow[i].toDouble())
            }
            lows.add(peak)
            val cur = chromaBetween(f, t, t + grid.beatMs)
            changes.add(prev?.let { cosineDistance(it, cur) } ?: 0.0)
            prev = cur
            k += 1
        }
        val l = normalize(lows)
        val c = normalize(changes)
        val score = DoubleArray(4)
        val count = IntArray(4)
        for (i in l.indices) {
            score[i % 4] += l[i] + 0.5 * c[i]
            count[i % 4] += 1
        }
        fun mean(d: Int): Double = score[d] / maxOf(1, count[d]).toDouble()
        var best = 0
        for (d in 1 until 4) if (mean(d) > mean(best)) best = d
        return best
    }
}
