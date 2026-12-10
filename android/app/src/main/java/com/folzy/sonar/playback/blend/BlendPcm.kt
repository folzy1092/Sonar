package com.folzy.sonar.playback.blend

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// Чистая часть декодирования для анализа сведения (docs/BLEND.md §4.1): свод каналов в моно и ресэмплинг до
// 11 025 Гц — на iPhone это делает `AVAssetReader` (`ios/Sonar/Playback/BlendAnalysisStore.swift`), на ПК — `blend.rs`;
// менять во всех местах: тот же файл должен давать на всех платформах почти тот же сигнал. Без Android API —
// `BlendPcmDecoder` кормит сюда куски PCM из `MediaCodec`.

object BlendPcm {
    private const val PCM16_SCALE = 32768f

    /** Чередующиеся отсчёты (L R L R …) → моно, среднее каналов. Хвост без полной группы отбрасывается. */
    fun monoFromPcm16(samples: ShortArray, count: Int, channels: Int): FloatArray {
        if (channels <= 0) return FloatArray(0)
        val frames = min(count, samples.size) / channels
        val out = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) sum += samples[f * channels + c] / PCM16_SCALE
            out[f] = sum / channels
        }
        return out
    }

    /** То же для `ENCODING_PCM_FLOAT` (отсчёты уже −1…1). */
    fun monoFromFloat(samples: FloatArray, count: Int, channels: Int): FloatArray {
        if (channels <= 0) return FloatArray(0)
        val frames = min(count, samples.size) / channels
        val out = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) sum += samples[f * channels + c]
            out[f] = sum / channels
        }
        return out
    }

    /** Всё сразу: моно [input] с частотой [from] → частота [to]. Для длинных сигналов — `PcmResampler` по кускам. */
    fun resample(input: FloatArray, from: Int, to: Int): FloatArray = PcmResampler(from, to).feed(input)
}

/**
 * Потоковый ресэмплер моно: каждый выходной отсчёт — среднее входных по окну длиной `from / to` (с дробными краями).
 * Понижение — как фильтр «скользящее среднее», он срезает то, что иначе сложилось бы в слышимые частоты; повышение
 * (редкие файлы ниже 11 025 Гц) — ступенчатое. Кусок можно резать где угодно: хвост окна ждёт следующий. Недобранное
 * окно в конце потока теряется (меньше одного выходного отсчёта).
 */
class PcmResampler(from: Int, to: Int) {
    private val step: Double = from.toDouble() / to
    private var carry = FloatArray(0)

    /** Где начинается следующее окно, в отсчётах от начала [carry]. */
    private var phase = 0.0

    init {
        require(from > 0 && to > 0) { "частоты должны быть положительными" }
    }

    fun feed(input: FloatArray): FloatArray {
        if (input.isEmpty()) return FloatArray(0)
        val all = if (carry.isEmpty()) input else carry + input
        val capacity = max(0, floor((all.size - phase) / step).toInt() + 1)
        val out = FloatArray(capacity)
        var n = 0
        var pos = phase
        while (pos + step <= all.size + EPS) {
            out[n++] = mean(all, pos, min(pos + step, all.size.toDouble()))
            pos += step
        }
        val drop = min(floor(pos).toInt(), all.size)
        carry = all.copyOfRange(drop, all.size)
        phase = pos - drop
        return if (n == out.size) out else out.copyOf(n)
    }

    private fun mean(all: FloatArray, from: Double, to: Double): Float {
        val first = floor(from).toInt()
        val last = ceil(to).toInt()
        var sum = 0.0
        for (i in first until last) {
            val overlap = min(to, i + 1.0) - max(from, i.toDouble())
            if (overlap > 0) sum += all[i] * overlap
        }
        return (sum / (to - from)).toFloat()
    }

    private companion object {
        /** Накопленная ошибка `pos += step` не должна терять последний отсчёт. */
        const val EPS = 1e-9
    }
}

/** Растущий массив отсчётов: без `ArrayList<Float>` (боксинг на десятках миллионов отсчётов). */
class FloatAccumulator(initialCapacity: Int = 1 shl 16) {
    private var data = FloatArray(max(1, initialCapacity))

    var size: Int = 0
        private set

    fun add(chunk: FloatArray) {
        ensure(size + chunk.size)
        chunk.copyInto(data, size)
        size += chunk.size
    }

    fun toArray(): FloatArray = data.copyOf(size)

    private fun ensure(needed: Int) {
        if (needed <= data.size) return
        var capacity = data.size
        while (capacity < needed) capacity = if (capacity > Int.MAX_VALUE / 2) needed else capacity * 2
        data = data.copyOf(capacity)
    }
}
