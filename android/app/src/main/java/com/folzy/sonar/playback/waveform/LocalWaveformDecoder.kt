package com.folzy.sonar.playback.waveform

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Второй декодер без вывода звука. Принимает только дескриптор готового локального файла. */
internal object LocalWaveformDecoder {
    private const val WAIT_US = 5_000L

    suspend fun decode(file: File, durationMs: Long): WaveformPeaks? {
        val extractor = MediaExtractor()
        try {
            file.inputStream().use { extractor.setDataSource(it.fd) }
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val buffer = ByteBuffer.allocateDirect(256 * 1024)
                val builder = builder(durationMs, format)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    buffer.position(0)
                    buffer.limit(size)
                    builder.append(buffer)
                    if (!extractor.advance()) break
                }
                return builder.finish()
            }

            val codec = MediaCodec.createDecoderByType(mime)
            try {
                // Фоновая задача, штатный декодер плеера имеет приоритет.
                format.setInteger(MediaFormat.KEY_PRIORITY, 1)
                codec.configure(format, null, null, 0)
                codec.start()
                return drain(extractor, codec, durationMs)
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private suspend fun drain(extractor: MediaExtractor, codec: MediaCodec, durationMs: Long): WaveformPeaks? {
        val info = MediaCodec.BufferInfo()
        var peaks: WaveformBuilder? = null
        var ended = false
        while (true) {
            currentCoroutineContext().ensureActive()
            var fed = false
            if (!ended) {
                val input = codec.dequeueInputBuffer(WAIT_US)
                if (input >= 0) {
                    val buffer = checkNotNull(codec.getInputBuffer(input))
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        ended = true
                    } else {
                        codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                        fed = true
                    }
                }
            }
            val output = codec.dequeueOutputBuffer(info, if (fed) 0L else WAIT_US)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && peaks != null) return null
            if (output < 0) continue
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val pcm = checkNotNull(codec.getOutputBuffer(output))
                    pcm.limit(info.offset + info.size)
                    pcm.position(info.offset)
                    val sink = peaks ?: builder(durationMs, codec.outputFormat).also { peaks = it }
                    sink.append(pcm)
                }
            } finally {
                codec.releaseOutputBuffer(output, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return peaks?.finish()
        }
    }

    private fun builder(durationMs: Long, format: MediaFormat): WaveformBuilder {
        val encoding = if (!format.containsKey(MediaFormat.KEY_PCM_ENCODING)) WaveformEncoding.S16
        else when (format.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
            AudioFormat.ENCODING_PCM_8BIT -> WaveformEncoding.U8
            AudioFormat.ENCODING_PCM_16BIT -> WaveformEncoding.S16
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> WaveformEncoding.S24
            AudioFormat.ENCODING_PCM_32BIT -> WaveformEncoding.S32
            AudioFormat.ENCODING_PCM_FLOAT -> WaveformEncoding.FLOAT
            else -> error("Неизвестный формат PCM")
        }
        return WaveformBuilder(durationMs, format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), encoding)
    }
}
