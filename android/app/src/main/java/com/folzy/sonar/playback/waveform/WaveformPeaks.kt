package com.folzy.sonar.playback.waveform

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Максимумы модуля по времени. Полоса другой ширины сворачивает их без повторного чтения аудио. */
internal class WaveformPeaks(private val values: FloatArray, private val frames: Int, private val step: Int) {
    fun columns(requested: Int): FloatArray {
        val count = requested.coerceIn(1, values.size)
        if (count == values.size) return values.copyOf()
        val result = FloatArray(count)
        // Включаем и последний неполный отрезок. Короткий пик между колонками не теряется и не дублируется.
        values.forEachIndexed { index, peak ->
            val column = ((index.toLong() * step * count) / frames).toInt()
            result[column] = maxOf(result[column], peak)
        }
        return result
    }
}

internal enum class WaveformEncoding(val bytes: Int) {
    U8(1), S16(2), S24(3), S32(4), FLOAT(4),
}

/** Память ограничена независимо от длины трека. PCM поступает целыми кадрами в порядке воспроизведения. */
internal class WaveformBuilder(
    private val durationMs: Long,
    private val sampleRate: Int,
    private val channels: Int,
    private val encoding: WaveformEncoding,
) {
    init {
        require(durationMs in 1..MAX_DURATION_MS && sampleRate in 8_000..192_000 && channels in 1..8)
    }

    private val expected = (durationMs * sampleRate / 1_000).toInt()
    private val tolerance = minOf(sampleRate, maxOf(sampleRate / 5, expected / 100), expected / 10)
    private val step = (expected + MAX_PEAKS - 1) / MAX_PEAKS
    private val peaks = FloatArray((expected + tolerance + step - 1) / step)
    private var frames = 0

    fun append(pcm: ByteBuffer) {
        val stride = channels * encoding.bytes
        require(pcm.remaining() % stride == 0)
        require(pcm.remaining() / stride <= expected + tolerance - frames)
        pcm.order(ByteOrder.LITTLE_ENDIAN)
        while (pcm.hasRemaining()) {
            val index = frames / step
            val take = minOf(step - frames % step, pcm.remaining() / stride)
            val end = pcm.position() + take * stride
            // Каналы не складываем: противофазный стереосигнал не должен превратиться в тишину.
            var peak = peaks[index]
            while (pcm.position() < end) {
                val sample = when (encoding) {
                    WaveformEncoding.U8 -> ((pcm.get().toInt() and 255) - 128) / 128f
                    WaveformEncoding.S16 -> pcm.short / 32768f
                    WaveformEncoding.S24 -> ((pcm.short.toInt() and 65535) or (pcm.get().toInt() shl 16)) / 8388608f
                    WaveformEncoding.S32 -> pcm.int / 2147483648f
                    WaveformEncoding.FLOAT -> pcm.float.also { require(it.isFinite()) }.coerceIn(-1f, 1f)
                }
                peak = maxOf(peak, abs(sample))
            }
            peaks[index] = peak
            frames += take
        }
    }

    fun finish(): WaveformPeaks? {
        if (frames == 0 || abs(frames - expected) > tolerance) return null
        return WaveformPeaks(peaks.copyOf((frames + step - 1) / step), frames, step)
    }

    companion object {
        const val MAX_DURATION_MS = 20 * 60 * 1000L
        private const val MAX_PEAKS = 8192
    }
}
