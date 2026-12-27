package com.folzy.sonar.playback.blend

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.folzy.sonar.core.blend.BlendAnalyzer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Декод файла в моно 11 025 Гц для анализа сведения (docs/BLEND.md §4.1) — порт `decodeMono` из
// `ios/Sonar/Playback/BlendAnalysisStore.swift` (там `AVAssetReader`) ↔ `windows/src-tauri/src/blend.rs`; менять во
// всех местах. Здесь — `MediaExtractor` + `MediaCodec`; каналы сводятся и частота понижается по кускам (`BlendPcm`),
// поэтому в памяти лежат только готовые 11 025 Гц, а не весь распакованный трек. В юнит-тестах не гоняется (нужен
// Android): чистая часть проверена в `BlendPcmTest`.

/** Файл → моно 11 025 Гц. Ошибка — `BlendAnalysisException` (`DECODE`, `TOO_LONG`). */
fun interface BlendDecoder {
    suspend fun decodeMono(file: File): FloatArray
}

class MediaCodecBlendDecoder(private val io: CoroutineDispatcher = Dispatchers.IO) : BlendDecoder {
    override suspend fun decodeMono(file: File): FloatArray = withContext(io) { decode(file) }

    internal suspend fun readClip(file: File, deck: TransitionClip.Deck) = withContext(io) {
        decode(file, deck)
        deck.finish()
    }

    private suspend fun decode(file: File, deck: TransitionClip.Deck? = null): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val format = audioFormat(extractor)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            // свой файл длиннее предела на iPhone не проверяется, но там и память другая: микс на три часа — это OOM, а не ошибка
            if (durationUs > BlendAnalysisFiles.MAX_DURATION_MS * US_PER_MS) throw BlendAnalysisException(BlendAnalysisError.TOO_LONG)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw BlendAnalysisException(BlendAnalysisError.DECODE)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            // После seek кодек может снова вычесть encoder-delay. Берём запас для декодера
            // и фильтров. Точный первый кадр выбирает Deck по времени исходной записи.
            if (deck != null && deck.decodeFromUs > 0) {
                extractor.seekTo(deck.decodeFromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            return pump(extractor, codec, format, deck)
        } catch (e: BlendAnalysisException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            throw BlendAnalysisException(BlendAnalysisError.DECODE)
        } catch (_: IllegalStateException) {
            throw BlendAnalysisException(BlendAnalysisError.DECODE)
        } catch (_: IllegalArgumentException) {
            throw BlendAnalysisException(BlendAnalysisError.DECODE)
        } finally {
            codec?.let {
                runCatching { it.stop() }
                it.release()
            }
            extractor.release()
        }
    }

    /** Первая звуковая дорожка выбрана у [extractor]. */
    private fun audioFormat(extractor: MediaExtractor): MediaFormat {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                extractor.selectTrack(i)
                return format
            }
        }
        throw BlendAnalysisException(BlendAnalysisError.DECODE)
    }

    /** Формат PCM на выходе кодека: частота, каналы, 16 бит или float. */
    private class Pcm(var rate: Int, var channels: Int, var float: Boolean) {
        fun update(format: MediaFormat) {
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                float = format.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
            }
        }
    }

    private suspend fun pump(extractor: MediaExtractor, codec: MediaCodec, format: MediaFormat, deck: TransitionClip.Deck?): FloatArray {
        val pcm = Pcm(rate = DEFAULT_RATE, channels = 2, float = false)
        pcm.update(format)
        var resampler = PcmResampler(pcm.rate, BlendAnalyzer.SAMPLE_RATE)
        val out = FloatAccumulator()
        val runtime = Runtime.getRuntime()
        val available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        // В пике живут растущий буфер, его точная копия и временные массивы анализа.
        val budget = minOf(MAX_SAMPLES.toLong(), available / (3 * Float.SIZE_BYTES))
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var idle = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            var progressed = false
            if (!inputDone) {
                val fed = feedInput(extractor, codec)
                inputDone = fed.done
                progressed = fed.moved
            }
            val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                index >= 0 -> {
                    progressed = true
                    if (info.size > 0 && deck != null) {
                        val stereo = stereoChunk(checkNotNull(codec.getOutputBuffer(index)), info, pcm)
                        if (deck.append(stereo, pcm.rate, info.presentationTimeUs / 1000.0)) {
                            codec.releaseOutputBuffer(index, false)
                            return FloatArray(0)
                        }
                    } else if (info.size > 0) {
                        val chunk = monoChunk(codec.getOutputBuffer(index), info, pcm)
                        val samples = resampler.feed(chunk)
                        if (out.size.toLong() + samples.size > budget) throw BlendAnalysisException(BlendAnalysisError.TOO_LONG)
                        out.add(samples)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return out.toArray()
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    progressed = true
                    val oldRate = pcm.rate
                    pcm.update(codec.outputFormat)
                    if (pcm.rate != oldRate) resampler = PcmResampler(pcm.rate, BlendAnalyzer.SAMPLE_RATE)
                }
            }
            idle = if (progressed) 0 else idle + 1
            if (idle > MAX_IDLE_LOOPS) throw BlendAnalysisException(BlendAnalysisError.DECODE)
        }
    }

    private class Fed(val moved: Boolean, val done: Boolean)

    /** Один кусок сжатого файла — в кодек. */
    private fun feedInput(extractor: MediaExtractor, codec: MediaCodec): Fed {
        val index = codec.dequeueInputBuffer(TIMEOUT_US)
        if (index < 0) return Fed(moved = false, done = false)
        val buffer = codec.getInputBuffer(index) ?: return Fed(moved = false, done = false)
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return Fed(moved = true, done = true)
        }
        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
        extractor.advance()
        return Fed(moved = true, done = false)
    }

    private fun stereoChunk(buffer: ByteBuffer, info: MediaCodec.BufferInfo, pcm: Pcm): FloatArray {
        require(pcm.channels in 1..2)
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        buffer.order(ByteOrder.nativeOrder())
        val count = info.size / (if (pcm.float) 4 else 2) / pcm.channels
        fun read() = if (pcm.float) buffer.float else buffer.short / 32768f
        val out = FloatArray(2 * count)
        for (i in 0 until count) {
            out[2*i] = read()
            out[2*i+1] = if (pcm.channels == 1) out[2*i] else read()
        }
        return out
    }

    private fun monoChunk(buffer: ByteBuffer?, info: MediaCodec.BufferInfo, pcm: Pcm): FloatArray {
        if (buffer == null) throw BlendAnalysisException(BlendAnalysisError.DECODE)
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        buffer.order(ByteOrder.nativeOrder())
        if (pcm.float) {
            val samples = FloatArray(info.size / Float.SIZE_BYTES)
            buffer.asFloatBuffer().get(samples)
            return BlendPcm.monoFromFloat(samples, samples.size, pcm.channels)
        }
        val samples = ShortArray(info.size / Short.SIZE_BYTES)
        buffer.asShortBuffer().get(samples)
        return BlendPcm.monoFromPcm16(samples, samples.size, pcm.channels)
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
        const val US_PER_MS = 1_000L
        const val DEFAULT_RATE = 44_100

        /** Столько пустых кругов подряд (~10 с) — кодек завис. */
        const val MAX_IDLE_LOOPS = 500

        /** Предел отсчётов на выходе: предел длины с запасом на неточные метаданные. */
        const val MAX_SAMPLES = (BlendAnalysisFiles.MAX_DURATION_MS / 1000.0 * BlendAnalyzer.SAMPLE_RATE * 1.25).toInt()
    }
}
