package com.folzy.sonar.playback.fx

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.blend.BlendDeckDsp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

@UnstableApi
class StereoCheckTest {
    @Test fun playerAndSystemMuteAlwaysWinAndNoLevelCanBoostTheProbe() {
        for (volume in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(0f, StereoSignal.level(false, volume, 1f))
            assertEquals(0f, StereoSignal.level(false, 1f, volume))
        }
        assertEquals(0f, StereoSignal.level(true, 1f, 1f))
        assertEquals(0.3f, StereoSignal.level(false, 0.4f, 0.3f))
        assertEquals(0.2f, StereoSignal.level(false, 0.2f, 0.6f))
        assertEquals(1f, StereoSignal.level(false, 2f, 1.5f))
        assertFalse(StereoSignal.busy(PlaybackState()))
        assertTrue(StereoSignal.busy(PlaybackState(isPlaying = true)))
        assertTrue(StereoSignal.busy(PlaybackState(waitingForAudio = true)))
        assertTrue(StereoSignal.busy(PlaybackState(isLoading = true)))
        assertTrue(StereoSignal.busy(PlaybackState(isRecap = true)))
        assertFailsWith<IllegalArgumentException> { StereoSignal.render(Int.MAX_VALUE) }
    }

    /** Штатные процессоры Media3 в порядке SoundFx. Прогон без эффектов, с переменным размером буферов. */
    private fun offline(rate: Int, input: FloatArray): FloatArray {
        val mix = BlendDeckDsp()
        val eq = Equalizer()
        val format = AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT)
        mix.configure(format)
        eq.configure(format)
        mix.flush(StreamMetadata.DEFAULT)
        eq.flush(StreamMetadata.DEFAULT)
        val out = FloatArray(input.size)
        val block = ByteBuffer.allocateDirect(1024 * 8).order(ByteOrder.nativeOrder())
        var cursor = 0
        var part = 0
        while (cursor < input.size) {
            val end = minOf(input.size, cursor + if (part++ % 2 == 0) 1024 * 2 else 255 * 2)
            block.clear()
            for (i in cursor until end) block.putFloat(input[i])
            block.flip()
            mix.queueInput(block)
            eq.queueInput(mix.output)
            val data = eq.output
            assertEquals((end - cursor) * Float.SIZE_BYTES, data.remaining())
            for (i in cursor until end) out[i] = data.float
            cursor = end
        }
        mix.reset()
        eq.reset()
        return out
    }

    private fun hz(samples: FloatArray, channel: Int, rate: Int): Double {
        val crossings = mutableListOf<Double>()
        for (i in 1 until 2 * rate) {
            val before = samples[2 * i + channel - 2].toDouble()
            val after = samples[2 * i + channel].toDouble()
            if (before < 0 && after >= 0) crossings += i - after / (after - before)
        }
        assertEquals(110, crossings.size)
        return (crossings.size - 1) * rate / (crossings.last() - crossings.first())
    }

    @Test fun stereoPulsesThroughTheOfflineChainAtBothRates() {
        for (rate in listOf(44_100, 48_000)) {
            val source = StereoSignal.render(rate)
            assertEquals(rate * 4, source.size)
            assertEquals(StereoSignal.Side.LEFT, StereoSignal.side(rate - 1, rate))
            assertEquals(StereoSignal.Side.RIGHT, StereoSignal.side(rate, rate))
            val data = offline(rate, source)
            val peak = data.maxOf { abs(it) }
            val leftHz = hz(data, 0, rate)
            val rightHz = hz(data, 1, rate)
            val frequencyErrorHz = maxOf(abs(leftHz - 440), abs(rightHz - 440))
            var leakage = 0f
            var delta = 0f
            var error = 0.0
            for (i in 0 until rate) {
                val t = i.toDouble() / rate - 0.25
                val envelope = sin(PI * t / 0.25)
                val expected = if (t >= 0 && t < 0.25) 0.035 * sin(2 * PI * 440 * t) * envelope * envelope else 0.0
                val left = data[2 * i]
                val right = data[2 * (i + rate) + 1]
                delta = maxOf(delta, abs(left - right))
                error = maxOf(error, abs(left - expected), abs(right - expected))
            }
            // Общие с iOS метрики считаем относительно буфера, поданного на вход цепочки.
            val frames = data.size / 2
            val energy = DoubleArray(2)
            var renderError = 0f
            val lag = IntArray(2)
            for (channel in 0..1) {
                val start = rate * channel + rate / 4
                var a = 0
                var b = 0
                for (i in 0 until frames) {
                    val n = 2 * i + channel
                    if (abs(source[n]) > abs(source[2 * a + channel])) a = i
                    if (abs(data[n]) > abs(data[2 * b + channel])) b = i
                    if (i !in start until start + rate / 4) leakage = maxOf(leakage, abs(data[n]))
                    renderError = maxOf(renderError, abs(source[n] - data[n]))
                    energy[channel] += data[n].toDouble() * data[n]
                }
                lag[channel] = b - a
            }
            val rms = energy.map { sqrt(it / frames) }
            println("Y08 sampleRate=$rate frames=$frames peak=$peak leftHz=$leftHz rightHz=$rightHz " +
                "frequencyErrorHz=$frequencyErrorHz leftDelayFrames=${lag[0]} rightDelayFrames=${lag[1]} " +
                "channelDelta=$delta leakagePeak=$leakage maxAbsError=$renderError leftRms=${rms[0]} rightRms=${rms[1]}")
            assertEquals(0f, renderError)
            assertEquals(0.035 * sqrt(3.0 / 128), rms[0], 1e-7)
            assertEquals(rms[0], rms[1])
            // Дискретный пик ниже амплитуды, поскольку максимум огибающей не совпадает с пиком синуса.
            assertEquals(if (rate == 44_100) 0.0349846456994 else 0.0349939336112, peak.toDouble(), 1e-8)
            assertTrue(peak <= 0.035f)
            assertTrue(error < 1e-7 && frequencyErrorHz < 0.001)
            assertEquals(0f, leakage)
            assertEquals(0f, delta)
            assertEquals(0, lag[0])
            assertEquals(0, lag[1])
        }
    }
}
