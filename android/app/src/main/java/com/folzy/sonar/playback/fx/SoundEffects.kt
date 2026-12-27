package com.folzy.sonar.playback.fx

import kotlin.math.abs
import kotlin.math.exp

/** Готовим коэффициенты один раз при выборе модели или смене частоты декодера. */
internal class SoundEffects(
    val space: SpaceParams,
    val reverb: Float,
    val correction: Correction?,
) {
    class Correction(val filters: Array<Biquad>, val gain: Float)

    companion object {
        fun plan(rate: Int, channels: Int, step: Int, amount: Double, profile: HeadphoneProfile?): SoundEffects {
            val space = SpaceParams.of(if (channels == 2) step else 0)
            val correction = profile?.let {
                val filters = it.filters.take(MAX_FILTERS).map { filter -> filter.coefficients(rate.toDouble()) }
                    .filterNot { f -> f.isIdentity }
                if (filters.isEmpty()) null else Correction(filters.toTypedArray(), it.gain)
            }
            return SoundEffects(space, space.reverb(amount).toFloat(), correction)
        }
        const val MAX_FILTERS = 20
    }
}

/** Две независимые цепи для плавной смены модели наушников. Память только на один дек. */
private class HeadphoneBank(channels: Int) {
    private val memory = DoubleArray(channels * SoundEffects.MAX_FILTERS * 2)
    var correction: SoundEffects.Correction? = null
        private set

    fun set(next: SoundEffects.Correction?) {
        memory.fill(0.0)
        correction = next
    }

    fun process(sample: Float, channel: Int): Float {
        val model = correction ?: return sample
        var m = channel * SoundEffects.MAX_FILTERS * 2
        var x = sample.toDouble() * model.gain
        for (f in model.filters) {
            val y = f.b0 * x + memory[m]
            memory[m] = f.b1 * x - f.a1 * y + memory[m + 1]
            memory[m + 1] = f.b2 * x - f.a2 * y
            x = if (abs(y) < 1e-20) 0.0 else y
            m += 2
        }
        return x.coerceIn(-16.0, 16.0).toFloat()
    }
}

/** До EQ — AutoEq, после — реверберация и пространство. Результат кодируем в PCM один раз. */
internal class EffectProcessor(rate: Int, private val channels: Int) {
    private val space = if (channels == 2) SpatialDsp(rate.toDouble()) else null
    private val reverb = Array(channels) { Reverb(rate, it) }
    private val smooth = (1 - exp(-100.0 / rate)).toFloat()
    private var wet = 0f
    private var target = 0f
    private var current = HeadphoneBank(channels)
    private var previous = HeadphoneBank(channels)
    private val fade = maxOf(1, (rate * .012).toInt())
    private var remaining = 0
    private var applied: SoundEffects? = null
    val active get() = current.correction != null || remaining > 0 || wet > 0 || target > 0 || space?.active == true
    var left = 0f
        private set
    var right = 0f
        private set

    fun reset() {
        current.set(null)
        previous.set(null)
        applied = null
        remaining = 0
        wet = 0f
        target = 0f
        space?.reset()
        for (line in reverb) line.reset()
    }

    fun begin(plan: SoundEffects) {
        if (plan === applied || remaining != 0) return
        space?.set(plan.space)
        target = plan.reverb
        if (applied == null) wet = target
        val old = current.correction
        val next = plan.correction
        if (old?.gain != next?.gain || !old?.filters.contentEquals(next?.filters)) {
            val temp = previous
            previous = current
            current = temp
            current.set(next)
            if (applied != null) remaining = fade
        }
        applied = plan
    }

    fun correct(x: Float, channel: Int): Float {
        val sample = if (x.isFinite()) x else 0f
        val result = current.process(sample, channel)
        if (remaining == 0) return result
        val mixed = result + (previous.process(sample, channel) - result) * (remaining.toFloat() / fade)
        if (channel == channels - 1) remaining--
        return mixed
    }

    fun process(l: Float, r: Float) {
        var a = l
        var b = r
        if (wet != target) {
            wet += (target - wet) * smooth
            if (abs(wet - target) < .00005f) {
                wet = target
                if (wet == 0f) for (line in reverb) line.reset()
            }
        }
        if (wet > 0f) {
            a = reverb[0].process(l, wet)
            if (channels == 2) b = reverb[1].process(r, wet)
        }
        if (space?.active == true) {
            space.process(a, b)
            a = space.left
            b = space.right
        }
        left = a.coerceIn(-1f, 1f)
        right = b.coerceIn(-1f, 1f)
    }
}
