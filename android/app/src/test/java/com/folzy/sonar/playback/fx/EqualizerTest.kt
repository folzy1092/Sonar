package com.folzy.sonar.playback.fx

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

// Процессор на синусе: плоский — без изменений, +12 дБ на 1 кГц — амплитуда растёт на ~12 дБ.
@UnstableApi
class EqualizerTest {
    private val sr = 48_000
    private val frames = sr / 2

    private fun gains(vararg pairs: Pair<Int, Double>): List<Double> =
        MutableList(12) { 0.0 }.also { list -> pairs.forEach { (band, db) -> list[band] = db } }

    private fun ready(encoding: Int, channels: Int = 2, configure: Equalizer.() -> Unit = {}): Equalizer =
        Equalizer().also {
            it.configure()
            it.configure(AudioFormat(sr, channels, encoding))
            it.flush()
        }

    private fun sine(frequency: Double, amplitude: Double, channels: Int): FloatArray {
        val out = FloatArray(frames * channels)
        for (i in 0 until frames) {
            val v = (amplitude * sin(2 * PI * frequency * i / sr)).toFloat()
            for (c in 0 until channels) out[i * channels + c] = v
        }
        return out
    }

    private fun floatBuffer(samples: FloatArray): ByteBuffer =
        ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder()).also { b ->
            samples.forEach { b.putFloat(it) }
            b.flip()
        }

    private fun pcmBuffer(samples: FloatArray): ByteBuffer =
        ByteBuffer.allocateDirect(samples.size * 2).order(ByteOrder.nativeOrder()).also { b ->
            samples.forEach { b.putShort((it * 32768f).toInt().coerceIn(-32768, 32767).toShort()) }
            b.flip()
        }

    private fun run(eq: Equalizer, input: ByteBuffer): ByteBuffer {
        eq.queueInput(input)
        val output = eq.getOutput()
        val copy = ByteBuffer.allocate(output.remaining()).order(ByteOrder.nativeOrder())
        copy.put(output)
        copy.flip()
        return copy
    }

    private fun readFloats(buffer: ByteBuffer): FloatArray = FloatArray(buffer.remaining() / 4) { buffer.getFloat() }

    private fun readPcm(buffer: ByteBuffer): FloatArray = FloatArray(buffer.remaining() / 2) { buffer.getShort() / 32768f }

    /** Амплитуда (RMS·√2) второй половины сигнала, левый канал — после того как фильтры устоялись. */
    private fun amplitude(samples: FloatArray, channels: Int): Double {
        var sum = 0.0
        var n = 0
        for (i in frames / 2 until frames) {
            val v = samples[i * channels].toDouble()
            sum += v * v
            n++
        }
        return sqrt(sum / n) * sqrt(2.0)
    }

    private fun db(ratio: Double) = 20 * log10(ratio)

    @Test
    fun flatCurveIsNotProcessingAndPassesSamplesThrough() {
        val eq = ready(C.ENCODING_PCM_FLOAT)
        assertFalse(eq.isProcessing)
        val input = sine(1000.0, 0.5, 2)
        val output = readFloats(run(eq, floatBuffer(input)))
        assertTrue(input.contentEquals(output))
    }

    @Test
    fun disabledEqualizerPassesSamplesThroughEvenWithCurve() {
        val eq = ready(C.ENCODING_PCM_FLOAT) {
            setGains(gains(5 to 12.0))
            setEnabled(false)
        }
        assertFalse(eq.isProcessing)
        val input = sine(1000.0, 0.5, 2)
        assertTrue(input.contentEquals(readFloats(run(eq, floatBuffer(input)))))
    }

    @Test
    fun plusTwelveDbAtOneKilohertzRaisesAmplitudeByTwelveDb() {
        val eq = ready(C.ENCODING_PCM_FLOAT) { setGains(gains(5 to 12.0)) }
        assertTrue(eq.isProcessing)
        val input = sine(1000.0, 0.1, 2)
        val output = readFloats(run(eq, floatBuffer(input)))
        assertEquals(12.0, db(amplitude(output, 2) / amplitude(input, 2)), 0.1)
    }

    @Test
    fun cutLowersAmplitudeAndOtherFrequenciesStayPut() {
        val eq = ready(C.ENCODING_PCM_FLOAT) { setGains(gains(5 to -6.0)) }
        val at1k = readFloats(run(eq, floatBuffer(sine(1000.0, 0.5, 2))))
        assertEquals(-6.0, db(amplitude(at1k, 2) / 0.5), 0.1)
        val farEq = ready(C.ENCODING_PCM_FLOAT) { setGains(gains(5 to -6.0)) }
        val at100 = readFloats(run(farEq, floatBuffer(sine(100.0, 0.5, 2))))
        assertEquals(0.0, db(amplitude(at100, 2) / 0.5), 0.5)
    }

    @Test
    fun pcm16WorksAndClipsInsteadOfWrapping() {
        val eq = ready(C.ENCODING_PCM_16BIT) { setGains(gains(5 to 12.0)) }
        val quiet = readPcm(run(eq, pcmBuffer(sine(1000.0, 0.1, 2))))
        assertEquals(12.0, db(amplitude(quiet, 2) / 0.1), 0.2)
        val loud = ready(C.ENCODING_PCM_16BIT) { setGains(gains(5 to 12.0)) }
        val clipped = readPcm(run(loud, pcmBuffer(sine(1000.0, 0.9, 2))))
        assertTrue(clipped.all { abs(it) <= 1.0f })
        assertTrue(clipped.any { abs(it) > 0.99f })
    }

    @Test
    fun channelsAreFilteredIndependently() {
        val eq = ready(C.ENCODING_PCM_FLOAT) { setGains(gains(5 to 12.0)) }
        val left = sine(1000.0, 0.1, 2)
        // правый канал — тишина
        for (i in 0 until frames) left[i * 2 + 1] = 0f
        val output = readFloats(run(eq, floatBuffer(left)))
        assertEquals(12.0, db(amplitude(output, 2) / 0.1), 0.2)
        assertTrue((0 until frames).all { output[it * 2 + 1] == 0f })
    }

    @Test
    fun curveChangedWhilePlayingTakesEffectOnNextBlock() {
        val eq = ready(C.ENCODING_PCM_FLOAT)
        val input = sine(1000.0, 0.1, 2)
        assertTrue(input.contentEquals(readFloats(run(eq, floatBuffer(input)))))
        eq.setGains(gains(5 to 12.0))
        val boosted = readFloats(run(eq, floatBuffer(input)))
        assertEquals(12.0, db(amplitude(boosted, 2) / amplitude(input, 2)), 0.2)
        eq.setEnabled(false)
        val eased = readFloats(run(eq, floatBuffer(input)))
        assertTrue(abs(eased[16]) > abs(input[16]) * 3)
        val end = (sr * 0.012).toInt() * 2
        assertTrue(input.copyOfRange(end, input.size).contentEquals(eased.copyOfRange(end, eased.size)))
        assertTrue(input.contentEquals(readFloats(run(eq, floatBuffer(input)))))
    }

    @Test
    fun newPresetStartsWithPriorFilterStateAndBothChannelsReachTheNewCurve() {
        val left = ready(C.ENCODING_PCM_FLOAT) { setGains(gains(5 to 9.0)) }
        val right = ready(C.ENCODING_PCM_FLOAT) { setGains(gains(5 to 9.0)) }
        val input = sine(493.0, 0.1, 2)
        run(left, floatBuffer(input))
        run(right, floatBuffer(input))
        left.setGains(gains(5 to -9.0, 4 to -6.0))
        val changed = readFloats(run(left, floatBuffer(input)))
        val old = readFloats(run(right, floatBuffer(input)))
        assertEquals(old[0], changed[0], .000001f)
        assertTrue((0 until frames).all { changed[2*it] == changed[2*it+1] })
        assertTrue(amplitude(changed, 2) < amplitude(old, 2) * .6)
    }

    @Test
    fun otherSampleRateRecomputesCoefficients() {
        val eq = Equalizer()
        eq.setGains(gains(5 to 12.0))
        eq.configure(AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
        eq.flush()
        val n = 22_050
        val input = FloatArray(n * 2)
        for (i in 0 until n) {
            val v = (0.1 * sin(2 * PI * 1000.0 * i / 44_100)).toFloat()
            input[i * 2] = v
            input[i * 2 + 1] = v
        }
        val output = readFloats(run(eq, floatBuffer(input)))
        var peak = 0f
        for (i in n / 2 until n) peak = maxOf(peak, abs(output[i * 2]))
        assertEquals(12.0, db(peak / 0.1), 0.3)
    }

    @Test
    fun unsupportedEncodingIsLeftAlone() {
        val eq = Equalizer()
        eq.setGains(gains(5 to 12.0))
        eq.configure(AudioFormat(sr, 2, C.ENCODING_PCM_24BIT))
        assertFalse(eq.isActive)
        assertFalse(eq.isProcessing)
    }

    @Test
    fun flushClearsFilterMemory() {
        val eq = ready(C.ENCODING_PCM_FLOAT) { setGains(gains(5 to 12.0)) }
        val input = sine(1000.0, 0.1, 2)
        val first = readFloats(run(eq, floatBuffer(input)))
        eq.flush()
        val second = readFloats(run(eq, floatBuffer(input)))
        assertTrue(first.contentEquals(second))
    }
}
