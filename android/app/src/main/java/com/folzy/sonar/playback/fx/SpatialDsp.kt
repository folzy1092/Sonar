package com.folzy.sonar.playback.fx

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Общие узлы Space.swift и space.ts. Параметры меняются в том же порядке. */
internal class SpaceParams private constructor(val values: DoubleArray, val send: Double) {
    fun reverb(amount: Double) = ((1.0 - (1.0 - amount.coerceIn(0.0, 1.0)) * (1.0 - send)) * 1000).roundToInt() / 1000.0

    companion object {
        const val MAX = 16
        private val nodes = sortedMapOf(
            0 to doubleArrayOf(0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            1 to doubleArrayOf(0.0, 0.0, 0.0, 1.25, 0.0, 0.0, 0.0, 0.0, 0.0),
            2 to doubleArrayOf(.05, .5, 0.0, .8, 0.0, 0.0, 0.0, 0.0, .05),
            3 to doubleArrayOf(.08, 1.0, 1.0, .5, 0.0, 0.0, 0.0, 0.0, .1),
            8 to doubleArrayOf(.14, 1.0, 1.0, .45, .35, 0.0, 0.0, 0.0, .22),
            12 to doubleArrayOf(.2, 1.0, 1.0, .4, .6, .5, .22, 0.0, .32),
            16 to doubleArrayOf(.26, 1.0, 1.0, .4, .8, .8, .3, 1.0, .4),
        )
        private val steps = Array(MAX + 1) { d ->
            val low = nodes.keys.last { it <= d }
            val high = nodes.keys.first { it >= d }
            val a = nodes.getValue(low)
            val b = nodes.getValue(high)
            val t = (d - low).toDouble() / maxOf(1, high - low)
            val v = DoubleArray(a.size) { i -> ((a[i] + (b[i] - a[i]) * t) * 1000).roundToInt() / 1000.0 }
            SpaceParams(v.copyOf(8), v.last())
        }
        fun of(d: Int) = steps[d.coerceIn(0, MAX)]
    }
}

/** Стерео. Разница времени прихода, тень головы, орбита и короткое отражение. */
internal class SpatialDsp(private val rate: Double) {
    private val smooth = 1 - exp(-10 / rate)
    private val lowPass = 1 - exp(-2 * PI * 1800 / rate)
    private val buffer = FloatArray(16_384)
    private val mask = buffer.size - 1
    private var pos = 0
    private var phase = 0.0
    private var movement = 0.0
    private var height = 0.0
    private var wobble = 0.0
    private var lpL = 0.0
    private var lpR = 0.0
    private val c = DoubleArray(8)
    private var target = SpaceParams.of(0).values
    private var mix = 0.0
    private var enabled = false
    val active get() = enabled || mix > 0
    var left = 0f
        private set
    var right = 0f
        private set

    fun set(params: SpaceParams) {
        enabled = params !== SpaceParams.of(0)
        if (!enabled) return
        target = params.values
        if (mix == 0.0) {
            target.copyInto(c)
            buffer.fill(0f)
            lpL = 0.0
            lpR = 0.0
        }
    }

    fun reset() {
        mix = 0.0
        phase = 0.0
        movement = 0.0
        height = 0.0
        wobble = 0.0
        enabled = false
        pos = 0
    }

    private fun read(delay: Double): Double {
        val location = pos - delay
        val index = floor(location).toInt()
        val fraction = location - index
        return buffer[index and mask] * (1 - fraction) + buffer[(index + 1) and mask] * fraction
    }

    fun process(l: Float, r: Float) {
        for (i in c.indices) c[i] += (target[i] - c[i]) * smooth
        mix += ((if (enabled) 1.0 else 0.0) - mix) * smooth
        if (!enabled && mix < .0005) mix = 0.0
        buffer[pos] = (l + r) * .5f
        wobble += .013 / rate
        wobble -= floor(wobble)
        phase += c[0] * (1 + .3 * c[7] * sin(2 * PI * wobble)) / rate
        movement += c[0] * .37 / rate
        height += (c[0] * .23 + .02) / rate
        phase -= floor(phase)
        movement -= floor(movement)
        height -= floor(height)
        val pan = c[1] * sin(2 * PI * phase)
        val front = 1 - c[2] + c[2] * cos(2 * PI * phase)
        val gL = sqrt(.5 * (1 - .85 * pan))
        val gR = sqrt(.5 * (1 + .85 * pan))
        val xL = read(maxOf(0.0, pan) * rate * .00066)
        val xR = read(maxOf(0.0, -pan) * rate * .00066)
        val distance = c[4] * (.5 + .5 * sin(2 * PI * movement))
        val brightness = 1 + .6 * c[5] * sin(2 * PI * height)
        val shadow = maxOf(0.0, -front) * .35 + .3 * distance
        lpL += (xL - lpL) * lowPass
        lpR += (xR - lpR) * lowPass
        val echo = if (c[6] > .0005) read(rate * .023) * c[6] else 0.0
        val eL = lpL + (xL - lpL) * (1 - minOf(.9, .6 * maxOf(0.0, pan) + shadow)) * brightness + echo * gR
        val eR = lpR + (xR - lpR) * (1 - minOf(.9, .6 * maxOf(0.0, -pan) + shadow)) * brightness + echo * gL
        val norm = (1 - .3 * distance + .15 * c[4]) * sqrt(2 / (1 + c[6] * c[6]))
        val side = (l - r) * .5 * c[3] * (1 + .25 * c[7] * sin(PI * movement + 1))
        left = (l + (gL * eL * norm + side - l) * mix).toFloat()
        right = (r + (gR * eR * norm - side - r) * mix).toFloat()
        pos = (pos + 1) and mask
    }
}

/** Линии задержки и уровни совпадают с Reverb в SoundFX.swift. */
internal class Reverb(rate: Int, channel: Int) {
    private class Line(val data: FloatArray, var index: Int = 0, var store: Float = 0f) {
        fun push(value: Float) {
            data[index] = value
            if (++index == data.size) index = 0
        }
        fun clear() {
            data.fill(0f)
            index = 0
            store = 0f
        }
    }

    private fun bank(lengths: IntArray) = Array(lengths.size) { i ->
        Line(FloatArray(maxOf(1, ((lengths[i] + spread) * scale).toInt())))
    }
    private val scale = rate / 44100.0
    private val spread = if (channel == 1) 23 else 0
    private val combs = bank(intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617))
    private val allPass = bank(intArrayOf(556, 441, 341, 225))

    fun reset() {
        for (line in combs) line.clear()
        for (line in allPass) line.clear()
    }

    fun process(x: Float, amount: Float): Float {
        var sum = 0f
        for (line in combs) {
            val sample = line.data[line.index]
            line.store = sample * .8f + line.store * .2f
            val value = x * .015f + line.store * .84f
            line.push(if (abs(value) < 1e-20f) 0f else value)
            sum += sample
        }
        for (line in allPass) {
            val delayed = line.data[line.index]
            line.push(sum + delayed * .5f)
            sum = delayed - sum
        }
        return x * (1 - amount * .4f) + sum * 3 * amount * .85f
    }
}
