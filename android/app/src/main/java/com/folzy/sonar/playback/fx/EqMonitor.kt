package com.folzy.sonar.playback.fx

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Менять вместе с EqualizerMonitor.swift. В редактор попадают только состояние замера и выбранная сторона. */
internal class EqAudition {
    @Volatile var dry = false
    @Volatile var ready = false
    @Volatile var ended = false
}

/** Разность мощностей одних и тех же кадров после весовых фильтров. Это не абсолютные LUFS.
 * Подготовка при смене формата. В PCM-цикле нет блокировок, выделений памяти и пересчёта коэффициентов. */
internal class EqMonitor(rate: Int, count: Int) {
    private class Weight(private val hp: Biquad, private val high: Biquad) {
        private class Filter(c: Biquad) {
            val b0 = c.b0.toFloat()
            val b1 = c.b1.toFloat()
            val b2 = c.b2.toFloat()
            val a1 = c.a1.toFloat()
            val a2 = c.a2.toFloat()
            var first = 0f
            var second = 0f
            fun apply(x: Float): Float {
                val y = b0 * x + first
                first = b1 * x - a1 * y + second
                second = b2 * x - a2 * y
                return y
            }
            fun reset() { first = 0f; second = 0f }
        }
        private val low = Filter(hp)
        private val shelf = Filter(high)
        fun power(x: Float): Double {
            val y = shelf.apply(low.apply(x)).toDouble()
            return y * y
        }
        fun reset() { low.reset(); shelf.reset() }
    }

    private val step = (1 - exp(-1 / (0.012 * rate))).toFloat()
    private val needed = (0.64 * rate).toInt()
    private val w = 2 * Math.PI * 38 / rate
    private val a = sin(w) / (2 * 10.0.pow(-6.0 / 20))
    private val k = (1 + cos(w)) / (2 * (1 + a))
    private val hp = Biquad(k, -2*k, k, -2*cos(w)/(1+a), (1-a)/(1+a))
    private val high = Biquad.highShelf(1682.0, 4.0, rate.toDouble())
    private val input = Array(minOf(count, 2)) { Weight(hp, high) }
    private val output = Array(minOf(count, 2)) { Weight(hp, high) }
    private var preamp = 1f
    private var initial = true
    private var audition: EqAudition? = null
    private var frames = 0
    private var sourcePower = 0.0
    private var filteredPower = 0.0
    private var dryGain = 0f
    private var wetGain = 1f
    private var dry = 0f
    private var wet = 1f
    private var targetDry = 0f
    private var targetWet = 1f
    private var measuring = false
    private var active = false
    val settled: Boolean get() = !active

    fun reset() {
        audition?.ended = true
        audition = null
        initial = true
    }

    fun begin(gain: Float, comparison: EqAudition?) {
        val request = comparison?.takeUnless { it.ended }
        if (initial || audition !== request || preamp != gain) {
            if (initial) { dry = 0f; wet = gain; initial = false }
            audition = request
            preamp = gain
            frames = 0
            sourcePower = 0.0
            filteredPower = 0.0
            measuring = request != null
            wetGain = gain
            dryGain = 0f
            request?.ready = false
            for (channel in input.indices) { input[channel].reset(); output[channel].reset() }
        }
        if (measuring && frames >= needed) {
            if (minOf(sourcePower, filteredPower) >= 1e-6 * frames && sourcePower.isFinite() && filteredPower.isFinite()) {
                val ratio = sqrt(filteredPower / sourcePower)
                dryGain = minOf(1.0, ratio * preamp).toFloat()
                wetGain = minOf(preamp, (1.0 / ratio).toFloat())
                measuring = false
                request?.ready = true
            }
            frames = 0
            sourcePower = 0.0
            filteredPower = 0.0
        }
        val original = !measuring && request?.dry == true
        targetDry = if (original) dryGain else 0f
        targetWet = if (original) 0f else wetGain
        active = request != null || gain != 1f || dry > 0f || wet != 1f
    }

    fun sample(source: Float, filtered: Float, channel: Int): Float {
        if (!active) return filtered
        if (measuring && channel < input.size) {
            sourcePower += input[channel].power(source)
            filteredPower += output[channel].power(filtered)
            if (channel == 0) frames++
        }
        if (channel == 0) {
            dry += (targetDry - dry) * step
            wet += (targetWet - wet) * step
        }
        return source * dry + filtered * wet
    }

    fun end() {
        if (audition == null && abs(wet - preamp) < 0.0001f && dry < 0.0001f) {
            dry = 0f
            wet = preamp
        }
    }
}
