package com.folzy.sonar.core.blend

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln1p
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

// Покадровые признаки для анализа сведения (docs/BLEND.md §4.3) — порт `ios/Sonar/Core/Blend/BlendFeatures.swift`
// ↔ `windows/src/player/blend/features.ts`; менять во всех местах.
//
// STFT 1024 / шаг 256 на 11 025 Гц, окно Ханна. Один проход по треку считает всё, что нужно дальше:
// громкость кадра, энергию низа и середины, спектральный поток по трём полосам (огибающая атак) и хрому.
// Спектры не храним — 5 минут трека это ~13 тысяч кадров, признаки занимают сотни килобайт.

/** Признаки кадров. Все массивы длиной `count`, кроме хромы (`count × 12`). */
class BlendFrames(
    val count: Int,
    /** RMS кадра во времени. */
    val rms: FloatArray,
    /** Энергия спектра ниже 200 Гц. */
    val low: FloatArray,
    /** Энергия 300 Гц – 3 кГц (грубый признак вокала). */
    val mid: FloatArray,
    /** Спектральный поток (рост модулей в логарифме) по полосам. */
    val fluxLow: FloatArray,
    val fluxMid: FloatArray,
    val fluxHigh: FloatArray,
    /** Хрома: `count × 12`, класс 0 — до. Энергия класса — средняя по его бинам. */
    val chroma: FloatArray,
)

/** Тишина по краям, мс. */
data class BlendSilence(val startMs: Double, val endMs: Double)

object BlendFeatures {
    const val SAMPLE_RATE = 11025
    const val FRAME = 1024
    const val HOP = 256

    /** Шаг кадра, мс (~23.2). */
    const val FRAME_MS = (HOP.toDouble() / SAMPLE_RATE) * 1000
    const val BIN_HZ = SAMPLE_RATE.toDouble() / FRAME
    const val LOW_MAX_HZ = 200.0
    const val MID_MIN_HZ = 300.0
    const val MID_MAX_HZ = 3000.0
    const val FLUX_HIGH_HZ = 3000.0
    const val CHROMA_MIN_HZ = 55.0
    const val CHROMA_MAX_HZ = 2000.0

    /** Тишина по краям — ниже стольких дБ от пика. */
    const val SILENCE_DB = -50.0

    /**
     * Поток атак опережает сам удар: кадр «видит» его раньше середины окна. Сдвиг подобран по щелчкам
     * (без него сетка встаёт на 12–15 мс раньше удара; тест сетки, `firstBeatMs` ±10 мс).
     */
    const val ONSET_SHIFT_MS = 13.0

    fun frameTimeMs(i: Int): Double = (i * HOP + FRAME / 2).toDouble() / SAMPLE_RATE * 1000 + ONSET_SHIFT_MS

    /** Кадр, на который приходится время `ms` (дробный). */
    fun frameAt(ms: Double): Double =
        (((ms - ONSET_SHIFT_MS) / 1000) * SAMPLE_RATE - (FRAME / 2).toDouble()) / HOP

    fun frameCount(samples: Int): Int = maxOf(1, (samples + HOP - 1) / HOP)

    private class PitchClasses(val pc: IntArray, val perClass: DoubleArray)

    /** Класс высоты бина: 0…11 (до = 0) или −1, если бин вне 55 Гц – 2 кГц; и сколько бинов в классе. */
    private fun pitchClasses(): PitchClasses {
        val pc = IntArray(FRAME / 2 + 1) { -1 }
        val perClass = DoubleArray(12)
        for (k in 1..(FRAME / 2)) {
            val hz = k * BIN_HZ
            if (hz < CHROMA_MIN_HZ || hz > CHROMA_MAX_HZ) continue
            val c = ((BlendMath.jsRoundInt(12 * log2(hz / 440)) + 9) % 12 + 12) % 12
            pc[k] = c
            perClass[c] += 1.0
        }
        return PitchClasses(pc, perClass)
    }

    /** Признаки всех кадров моно-сигнала 11 025 Гц. */
    fun frames(x: FloatArray, checkActive: () -> Unit = {}): BlendFrames {
        val count = frameCount(x.size)
        val rms = FloatArray(count)
        val low = FloatArray(count)
        val mid = FloatArray(count)
        val fluxLow = FloatArray(count)
        val fluxMid = FloatArray(count)
        val fluxHigh = FloatArray(count)
        val chroma = FloatArray(count * 12)

        val fft = BlendFFT(FRAME)
        val win = BlendFFT.hann(FRAME)
        val re = FloatArray(FRAME)
        val im = FloatArray(FRAME)
        val bins = FRAME / 2 + 1
        var prev = FloatArray(bins)
        var cur = FloatArray(bins)
        val classes = pitchClasses()
        val pc = classes.pc
        val perClass = classes.perClass
        val lowTop = floor(LOW_MAX_HZ / BIN_HZ).toInt()
        val midLo = ceil(MID_MIN_HZ / BIN_HZ).toInt()
        val midHi = floor(MID_MAX_HZ / BIN_HZ).toInt()
        val highLo = ceil(FLUX_HIGH_HZ / BIN_HZ).toInt()

        for (f in 0 until count) {
            if (f % 32 == 0) checkActive()
            val start = f * HOP
            var sq = 0.0
            for (i in 0 until FRAME) {
                val s = if (start + i < x.size) x[start + i] else 0f
                sq += s.toDouble() * s.toDouble()
                re[i] = (s.toDouble() * win[i].toDouble()).toFloat()
                im[i] = 0f
            }
            rms[f] = sqrt(sq / FRAME).toFloat()
            fft.transform(re, im)
            var bandLow = 0.0
            var bandMid = 0.0
            var fl = 0.0
            var fm = 0.0
            var fh = 0.0
            val base = f * 12
            for (k in 1 until bins) {
                val r = re[k].toDouble()
                val j = im[k].toDouble()
                val e = r * r + j * j
                val m = ln1p(sqrt(e))
                cur[k] = m.toFloat()
                val p = prev[k].toDouble()
                val rise = if (f > 0 && m > p) m - p else 0.0
                if (k <= lowTop) {
                    bandLow += e
                    fl += rise
                } else if (k < highLo) {
                    fm += rise
                } else {
                    fh += rise
                }
                if (k in midLo..midHi) bandMid += e
                val c = pc[k]
                if (c >= 0) chroma[base + c] = (chroma[base + c].toDouble() + e).toFloat()
            }
            for (c in 0 until 12) {
                val n = if (perClass[c] == 0.0) 1.0 else perClass[c]
                chroma[base + c] = (chroma[base + c].toDouble() / n).toFloat()
            }
            low[f] = bandLow.toFloat()
            mid[f] = bandMid.toFloat()
            fluxLow[f] = fl.toFloat()
            fluxMid[f] = fm.toFloat()
            fluxHigh[f] = fh.toFloat()
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return BlendFrames(count, rms, low, mid, fluxLow, fluxMid, fluxHigh, chroma)
    }

    /** Тишина по краям: первый и последний кадр громче −50 дБ от пика. */
    fun silenceBounds(f: BlendFrames, durationMs: Double): BlendSilence {
        var peak = 0.0
        for (i in 0 until f.count) peak = maxOf(peak, f.rms[i].toDouble())
        if (peak <= 0) return BlendSilence(0.0, durationMs)
        val floor = peak * 10.0.pow(SILENCE_DB / 20)
        var first = 0
        while (first < f.count - 1 && f.rms[first].toDouble() < floor) first += 1
        var last = f.count - 1
        while (last > first && f.rms[last].toDouble() < floor) last -= 1
        val startMs = (first * HOP).toDouble() / SAMPLE_RATE * 1000
        val endMs = minOf(durationMs, (last * HOP + FRAME).toDouble() / SAMPLE_RATE * 1000)
        return BlendSilence(startMs, endMs)
    }
}
