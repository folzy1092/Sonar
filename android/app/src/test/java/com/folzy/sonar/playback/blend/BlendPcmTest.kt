package com.folzy.sonar.playback.blend

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Свод в моно и ресэмплинг до 11 025 Гц для анализа сведения: синус 44 100 Гц стерео → 11 025 Гц моно, частота та же.

class BlendPcmTest {
    private fun sine(freq: Double, rate: Int, seconds: Double): FloatArray =
        FloatArray((rate * seconds).toInt()) { sin(2 * PI * freq * it / rate).toFloat() }

    /** Амплитуда составляющей [freq] в [signal] (одна точка преобразования Фурье). */
    private fun power(signal: FloatArray, freq: Double, rate: Int): Double {
        var re = 0.0
        var im = 0.0
        for (i in signal.indices) {
            val phase = 2 * PI * freq * i / rate
            re += signal[i] * cos(phase)
            im += signal[i] * sin(phase)
        }
        return sqrt(re * re + im * im) / signal.size * 2
    }

    private fun interleave(left: FloatArray, right: FloatArray): ShortArray =
        ShortArray(left.size * 2) { i ->
            val v = if (i % 2 == 0) left[i / 2] else right[i / 2]
            (v * 32767f).toInt().toShort()
        }

    @Test
    fun stereoSine44100BecomesMono11025WithSameFrequency() {
        val tone = sine(440.0, 44_100, 2.0)
        val stereo = interleave(tone, tone)

        val mono = BlendPcm.monoFromPcm16(stereo, stereo.size, channels = 2)
        val out = BlendPcm.resample(mono, 44_100, 11_025)

        assertEquals(11_025 * 2, out.size)
        assertTrue(power(out, 440.0, 11_025) > 0.9, "440 Гц на месте")
        assertTrue(power(out, 880.0, 11_025) < 0.05, "и это не удвоенная частота")
        assertTrue(power(out, 300.0, 11_025) < 0.05, "и не сползла")
    }

    @Test
    fun frequencyIsKeptForNonIntegerRatio() {
        val tone = sine(1_000.0, 48_000, 2.0)

        val out = BlendPcm.resample(tone, 48_000, 11_025)

        assertTrue(abs(out.size - 22_050) <= 1, "длина ${out.size}")
        assertTrue(power(out, 1_000.0, 11_025) > 0.9)
        assertTrue(power(out, 1_300.0, 11_025) < 0.05)
    }

    @Test
    fun lowerRateIsUpsampled() {
        val tone = sine(200.0, 8_000, 1.0)

        val out = BlendPcm.resample(tone, 8_000, 11_025)

        assertTrue(abs(out.size - 11_025) <= 1)
        assertTrue(power(out, 200.0, 11_025) > 0.9)
    }

    @Test
    fun sameRateKeepsSamples() {
        val tone = sine(440.0, 11_025, 0.5)

        val out = BlendPcm.resample(tone, 11_025, 11_025)

        assertEquals(tone.size, out.size)
        for (i in tone.indices) assertEquals(tone[i], out[i], 1e-5f)
    }

    @Test
    fun chunkedFeedGivesSameResultAsWhole() {
        for (rate in listOf(44_100, 48_000, 22_050)) {
            val tone = sine(523.0, rate, 1.5)
            val whole = PcmResampler(rate, 11_025).feed(tone)

            val chunked = FloatAccumulator(4)
            val resampler = PcmResampler(rate, 11_025)
            var at = 0
            var size = 777
            while (at < tone.size) {
                val end = minOf(tone.size, at + size)
                chunked.add(resampler.feed(tone.copyOfRange(at, end)))
                at = end
                size = if (size == 777) 5 else if (size == 5) 4_099 else 777
            }
            val parts = chunked.toArray()

            assertEquals(whole.size, parts.size, "длина при $rate Гц")
            for (i in whole.indices) assertEquals(whole[i], parts[i], 1e-5f, "отсчёт $i при $rate Гц")
        }
    }

    @Test
    fun emptyChunkGivesNothing() {
        assertEquals(0, PcmResampler(44_100, 11_025).feed(FloatArray(0)).size)
    }

    @Test
    fun partialWindowWaitsForNextChunk() {
        val resampler = PcmResampler(44_100, 11_025)
        assertEquals(0, resampler.feed(floatArrayOf(1f, 1f, 1f)).size)
        val out = resampler.feed(floatArrayOf(1f, 1f))
        assertEquals(1, out.size)
        assertEquals(1f, out[0], 1e-6f)
    }

    @Test
    fun monoAveragesChannelsAndDropsUnpairedTail() {
        val pcm = shortArrayOf(16_384, -16_384, 32_767, 0, 5)

        val mono = BlendPcm.monoFromPcm16(pcm, pcm.size, channels = 2)

        assertEquals(2, mono.size)
        assertEquals(0f, mono[0], 1e-6f)
        assertEquals(0.5f, mono[1], 1e-3f)
    }

    @Test
    fun monoOfSixChannelsAndOfFloatInput() {
        val six = ShortArray(12) { 6_553 }
        assertEquals(2, BlendPcm.monoFromPcm16(six, six.size, 6).size)
        assertEquals(0.2f, BlendPcm.monoFromPcm16(six, six.size, 6)[0], 1e-3f)

        val floats = floatArrayOf(0.5f, -0.5f, 0.25f, 0.75f)
        val mono = BlendPcm.monoFromFloat(floats, floats.size, 2)
        assertEquals(listOf(0f, 0.5f), mono.toList())
    }

    @Test
    fun zeroChannelsGiveEmpty() {
        assertEquals(0, BlendPcm.monoFromPcm16(ShortArray(4), 4, 0).size)
        assertEquals(0, BlendPcm.monoFromFloat(FloatArray(4), 4, 0).size)
    }

    @Test
    fun accumulatorGrowsAndKeepsOrder() {
        val acc = FloatAccumulator(2)
        acc.add(floatArrayOf(1f, 2f, 3f))
        acc.add(floatArrayOf(4f))
        acc.add(FloatArray(0))
        assertEquals(4, acc.size)
        assertEquals(listOf(1f, 2f, 3f, 4f), acc.toArray().toList())
    }
}
