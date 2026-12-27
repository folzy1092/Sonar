package com.folzy.sonar.playback.fx

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.features.player.EqualizerLogic
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

@UnstableApi
class EqualizerResponseTest {
    // Те же 24 точки, уровень и длина синуса, что в windows/tests/studio/eq_response.py.
    private val gains = listOf(3, 5, 7, 3, -4, 8, 4, 2, -2, 9, 2, 3).map { it.toDouble() }

    @Test fun measuredMedia3MatchesTheDisplayedCascadeAcrossRateChanges() {
        val eq = Equalizer()
        eq.setGains(gains)
        for (rate in listOf(32_000, 44_100, 48_000, 96_000)) {
            val response = EqualizerLogic.response(gains, rate)
            assertEquals(rate, response.rate)
            assertFalse(response.estimate)
            eq.configure(AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
            val count = (rate * 0.55).roundToInt()
            val input = ByteBuffer.allocateDirect(count * 8).order(ByteOrder.nativeOrder())
            var worst = 0.0
            for (index in listOf(0, 51, 105, 155, 202, 249)) {
                val hz = (20 * (minOf(20_000.0, rate / 2.0 - 1) / 20).pow(index / 255.0)).toFloat().toDouble()
                input.clear()
                repeat(count) { i ->
                    input.putFloat((0.04 * sin(2 * PI * i * hz / rate)).toFloat())
                    input.putFloat(0f)
                }
                input.flip()
                eq.flush(StreamMetadata.DEFAULT)
                eq.queueInput(input)
                val out = eq.output
                assertEquals(count * 8, out.remaining())
                val cycles = (0.3 * hz).roundToInt()
                val measuredFrames = (cycles * rate / hz).roundToInt()
                out.position((count - measuredFrames) * 8)
                var sum = 0.0
                while (out.hasRemaining()) {
                    val y = out.float.toDouble()
                    sum += y * y
                    assertEquals(0f, out.float)
                }
                val expected = response.points[index].second
                val measured = 20 * log10(sqrt(2 * sum / measuredFrames) / 0.04)
                val delta = abs(measured - expected)
                worst = maxOf(worst, delta)
                println("Y02 sampleRate=$rate frequency=$hz expectedDb=$expected measuredDb=$measured errorDb=$delta")
            }
            println("Y02 sampleRate=$rate peakDb=${response.peak} maxAbsErrorDb=$worst")
            assertTrue(worst < 0.01, "Разница при $rate Гц составила $worst дБ")
        }
        eq.reset()
    }

    @Test fun bypassedBandsRemainStoredButNeverAffectThePrediction() {
        val original = EqMath.flat.mapIndexed { i, _ -> if (i >= 10) 12.0 else 0.0 }
        val low = EqualizerLogic.response(original, 32_000)
        assertEquals(listOf(10, 11), low.unavailable)
        assertTrue(low.points.all { it.second == 0.0 })
        assertEquals(0.0, low.headroom)
        val high = EqualizerLogic.response(original, 48_000)
        assertTrue(high.unavailable.isEmpty())
        assertTrue(high.peak > 12.0)
        assertTrue(high.span > 12.0)
        assertEquals(12.0, original.last())
        assertTrue(EqualizerLogic.response(original, null).estimate)
        assertTrue(EqualizerLogic.response(original, -1).estimate)
        assertEquals(0.0, EqualizerLogic.response(List(12) { -12.0 }, 48_000).headroom)
    }

    @Test fun realCurveMayExceedOneSliderAndStaysInBoundsWithEitherSampleRate() {
        for (rate in listOf(8000, 32_000, 44_100, 48_000, 96_000, 192_000, 384_000)) {
            val result = EqualizerLogic.response(List(12) { 12.0 }, rate)
            assertTrue(result.headroom.isFinite() && result.headroom > 12.0)
            assertTrue(result.points.all { it.first in 0.0..1.0 && abs(it.second) <= result.span })
            assertTrue(result.bands.filterNotNull().all { it.first in 0.0..1.0 && abs(it.second) <= result.span })
            assertTrue(result.bands.filterNotNull().any { it.second > 12.0 })
            assertEquals(EqMath.filters(List(12) { 12.0 }, rate.toDouble()).map { it.isIdentity }, result.bands.map { it == null })
        }
    }
}
