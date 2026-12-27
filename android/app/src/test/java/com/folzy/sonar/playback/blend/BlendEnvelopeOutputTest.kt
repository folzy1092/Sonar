package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendBarMap
import com.folzy.sonar.core.blend.BlendDeckProgram
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.BlendMix
import com.folzy.sonar.core.blend.BlendPlanner
import com.folzy.sonar.core.blend.BlendSide
import com.folzy.sonar.core.blend.BlendVocalTiming
import com.folzy.sonar.core.blend.TransitionPlan
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** E05, E06. Измерения с выхода обработчика Media3 до устройства, по тем же точкам, что в BlendLocalEnvelopeTests. */
class BlendEnvelopeOutputTest {
    private val raw = BlendFixtures.planOf(BlendKind.SMOOTH).copy(sync = false, bars = 8,
        tempoA = 120.0, tempoB = 120.0, inMs = 0.0, inAtBar = 0, outMs = 104000.0, endAMs = 120000.0)

    private fun deck(rate: Int, plan: TransitionPlan, analysis: BlendAnalysis, side: BlendSide, start: Double): BlendDspCore {
        val map = if (side == BlendSide.A) BlendBarMap.a(plan, analysis) else BlendBarMap.b(plan, analysis)
        return BlendDspCore().apply {
            prepare(rate.toDouble(), 1)
            start(BlendDeckProgram(BlendMix.curvesFor(plan, rate / 2.0), side, 1.0, map), 0.0)
            anchor(start)
        }
    }

    private fun process(core: BlendDspCore, data: FloatArray) {
        assertTrue(core.beginBlock(data.size))
        core.processBlock(data, data.size)
    }

    @Test
    fun voiceDucksHighAttacksWithoutResonanceAndEndsDry() {
        val a = BlendFixtures.track("sc:a", bpm = 120.0)
        val values = a.bars.energy.map { 0.8 }
        val b = a.copy(ref = "ym:b", bars = a.bars.copy(highAttack = values, energy = values, onsets = values))
        val vocals = BlendVocalTiming(0.95, listOf(BlendVocalTiming.Span(112000.0, 116000.0, BlendVocalTiming.Role.MAIN)))
        val plan = BlendPlanner.protectVoice(raw, a, b, BlendFixtures.opts.copy(vocalsA = vocals))
        for (rate in listOf(44100, 48000)) {
            fun power(p: TransitionPlan, hz: Int): Double {
                val core = deck(rate, p, b, BlendSide.B, 9800.0)
                var energy = 0.0
                repeat(12) { block ->
                    val data = FloatArray(512) { (0.02 * sin(2 * PI * hz * (block * 512 + it) / rate)).toFloat() }
                    process(core, data)
                    for (v in data) {
                        assertTrue(abs(v) < 0.021f)
                        if (block >= 4) energy += v.toDouble() * v
                    }
                }
                core.anchor(17000.0)
                val tail = FloatArray(512) { 0.012f }
                process(core, tail)
                for (i in 128 until tail.size) assertEquals(0.012f, tail[i], 0.000001f)
                core.start(null, 0.0)
                assertFalse(core.beginBlock(512))
                return energy
            }
            val response = listOf(100, 1000, 2500, 3200, 4000, 6000, 9000, 12000, 18000).map { hz ->
                10 * log10(power(plan, hz) / power(raw, hz))
            }
            println("E06 $rate Гц, отклонение в дБ $response")
            assertTrue(response.all { it in -4.55..0.05 })
            assertEquals(0.0, response.first(), 0.03)
            assertEquals(-2.25, response[3], 0.12)
            assertEquals(-4.5, response.last(), 0.06)
        }
    }

    @Test
    fun twoDeckAmbientPowerIsSteadierThanEqualPowerWithoutGrid() {
        val a = BlendFixtures.track("sc:a", bpm = 120.0, gridStable = false).copy(localLufs = List(134) { -30.0 })
        fun boost(sec: Double) = if (sec in 4.0..14.0) 6 * sin(PI * (sec - 4) / 10).pow(2) else 0.0
        val b = a.copy(ref = "ym:b", localLufs = List(134) { -30.0 + boost(it.toDouble()) })
        val adjusted = BlendPlanner.balanceAmbient(raw, a, b)
        for (rate in listOf(44100, 48000)) {
            fun spread(p: TransitionPlan): Double {
                val left = deck(rate, p, a, BlendSide.A, raw.outMs)
                val right = deck(rate, p, b, BlendSide.B, 0.0)
                val n = rate / 100
                val power = DoubleArray(16)
                repeat(1600) { block ->
                    val gain = 10.0.pow(boost(block * 0.01) / 20)
                    val x = FloatArray(n) { (0.02 * sin(2 * PI * 400 * it / rate)).toFloat() }
                    val y = FloatArray(n) { (0.02 * gain * sin(2 * PI * 700 * it / rate)).toFloat() }
                    process(left, x)
                    process(right, y)
                    for (i in 0 until n) {
                        val sum = x[i].toDouble() + y[i]
                        power[block / 100] += sum * sum
                    }
                }
                return 10 * log10(power.max() / power.min())
            }
            // У обычного Smooth есть эквализация. Для чистого equal-power задаём единичную поправку.
            val smooth = spread(raw)
            val before = spread(raw.copy(ambientTrim = List(17) { 1.0 }))
            val after = spread(adjusted)
            println("E05 $rate Гц, разброс мощности в дБ. Smooth $smooth, equal-power $before, локальный $after")
            assertTrue(before > 3 && after < 1 && after < before / 3 && after < smooth)
        }
    }
}
