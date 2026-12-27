package com.folzy.sonar.playback.waveform

import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WaveformPeaksTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun compareWithDecodedStereoWavInUnevenBuffersAtSeveralWidths() {
        // Отдельно генерируем WAVE с тишиной, противофазой, отрицательным пиком и пиком в самом конце.
        val frames = 48_000
        val samples = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { i ->
            val left = when (i) {
                10_000 -> -32768
                in 18_000..<24_000 -> 13_015
                else -> 0
            }
            val right = when (i) {
                0 -> -17
                47_999 -> 32_767
                in 18_000..<24_000 -> -13_015
                else -> 0
            }
            samples.putShort(left.toShort()).putShort(right.toShort())
        }
        val file = temp.newFile("test.wav")
        val format = AudioFormat(frames.toFloat(), 16, 2, true, false)
        AudioInputStream(samples.array().inputStream(), format, frames.toLong()).use {
            AudioSystem.write(it, AudioFileFormat.Type.WAVE, file)
        }
        val builder = WaveformBuilder(1000L, frames, 2, WaveformEncoding.S16)
        AudioSystem.getAudioInputStream(file).use { decoded ->
            val chunk = ByteArray(4 * 187)
            while (true) {
                val count = decoded.read(chunk)
                if (count < 0) break
                builder.append(ByteBuffer.wrap(chunk, 0, count))
            }
        }
        val peaks = assertNotNull(builder.finish())
        // Эталон из исходных кадров, без обращения к внутренним отрезкам свёртки.
        for (width in listOf(1, 4, 100, 200, 400, 1000, 8000)) {
            val reference = FloatArray(width)
            repeat(frames) { i ->
                val peak = maxOf(abs(samples.getShort(i * 4).toInt()), abs(samples.getShort(i * 4 + 2).toInt()))
                val column = i * width / frames
                reference[column] = maxOf(reference[column], peak / 32768f)
            }
            assertContentEquals(reference, peaks.columns(width), "Ширина $width")
        }
    }

    @Test fun lastPartialWindowAndOneFrameImpulseSurviveOddWidths() {
        val frames = 44_100
        val pcm = ByteBuffer.allocateDirect(frames * 8 + 20).order(ByteOrder.LITTLE_ENDIAN)
        pcm.position(20)
        repeat(frames) { i ->
            pcm.putFloat(if (i == frames - 1) -1.3f else 0f)
            pcm.putFloat(if (i == 15_719) 0.67f else 0f)
        }
        pcm.position(20)
        val builder = WaveformBuilder(1000L, frames, 2, WaveformEncoding.FLOAT)
        builder.append(pcm)
        val peaks = assertNotNull(builder.finish())
        for (width in listOf(7, 113, 315, 679, 8041)) {
            val columns = peaks.columns(width)
            assertEquals(1f, columns.last())
            assertEquals(1, columns.count { it == 0.67f })
            assertEquals(2, columns.count { it != 0f })
        }
    }

    @Test fun packedPcmAndSilence() {
        val patterns = mapOf(
            WaveformEncoding.U8 to byteArrayOf(64),
            WaveformEncoding.S16 to byteArrayOf(0, -64),
            WaveformEncoding.S24 to byteArrayOf(0, 0, -64),
            WaveformEncoding.S32 to byteArrayOf(0, 0, 0, -64),
        )
        for ((encoding, pattern) in patterns) {
            val builder = WaveformBuilder(1L, 8_000, 1, encoding)
            repeat(8) { builder.append(ByteBuffer.wrap(pattern)) }
            assertContentEquals(floatArrayOf(.5f), assertNotNull(builder.finish()).columns(1))
        }
        val silence = WaveformBuilder(1L, 8_000, 2, WaveformEncoding.S16)
        silence.append(ByteBuffer.allocate(32))
        assertContentEquals(FloatArray(8), assertNotNull(silence.finish()).columns(Int.MAX_VALUE))
    }

    @Test fun truncatedOrUnusableAudioHasNoPeaks() {
        val stereo = WaveformBuilder(1000L, 48_000, 2, WaveformEncoding.S16)
        assertNull(stereo.finish())
        stereo.append(ByteBuffer.allocate(1_024))
        assertNull(stereo.finish())
        assertFailsWith<IllegalArgumentException> { stereo.append(ByteBuffer.allocate(3)) }
        assertFailsWith<IllegalArgumentException> { stereo.append(ByteBuffer.allocate(300_000)) }
        val floats = WaveformBuilder(1L, 8_000, 1, WaveformEncoding.FLOAT)
        val nan = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        nan.putFloat(0, Float.NaN)
        assertFailsWith<IllegalArgumentException> { floats.append(nan) }
        assertFailsWith<IllegalArgumentException> { WaveformBuilder(Long.MAX_VALUE, 1, 0, WaveformEncoding.U8) }
    }
}
