package com.folzy.sonar.playback.waveform

import com.folzy.sonar.playback.PlaybackState
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Очередная запись того же ref или другой аккаунт не должны получить запоздавший результат. */
internal data class WaveformSource(val owner: Long, val epoch: Long, val ref: String, val durationMs: Long) {
    companion object {
        fun from(state: PlaybackState, enabled: Boolean): WaveformSource? {
            val signal = state.audioSignal
            if (!enabled || state.isLoading || state.isRecap || signal?.local != true || signal.hls ||
                state.durationMs !in 1..WaveformBuilder.MAX_DURATION_MS) return null
            val track = state.current ?: return null
            return WaveformSource(state.accountGeneration, state.timelineEpoch, track.ref, state.durationMs)
        }
    }
}

/** Только в памяти процесса, не более 12 наборов пиков (~420 КиБ). Не храним аудио на диске повторно. */
internal class WaveformCache(
    private val decode: suspend (File, Long) -> WaveformPeaks? = LocalWaveformDecoder::decode,
) {
    private data class Version(
        val file: File, val id: Any?, val bytes: Long, val changed: FileTime, val durationMs: Long,
    )
    private val entries = LinkedHashMap<Version, WaveformPeaks>(12, 0.75f, true)
    private val lock = Mutex()
    private var owner: Long? = null

    private fun version(file: File, durationMs: Long): Version? {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        if (!attrs.isRegularFile || attrs.size() !in 1..256L * 1024 * 1024) return null
        return Version(file, attrs.fileKey(), attrs.size(), attrs.lastModifiedTime(), durationMs)
    }

    suspend fun load(source: WaveformSource, file: File): WaveformPeaks? = withContext(Dispatchers.IO) {
        // Один фоновый декодер. Быстрое переключение или закрытие экрана отменяют ожидание и чтение.
        lock.withLock {
            if (owner != source.owner) {
                entries.clear()
                owner = source.owner
            }
            try {
                val key = version(file, source.durationMs) ?: return@withLock null
                entries[key]?.let { return@withLock it }
                val peaks = withTimeoutOrNull(15_000L) { decode(file, source.durationMs) } ?: return@withLock null
                currentCoroutineContext().ensureActive()
                if (key != version(file, source.durationMs)) return@withLock null
                entries[key] = peaks
                if (entries.size > 12) entries.remove(entries.keys.first())
                peaks
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Файл мог исчезнуть. Без анализа остаётся обычная полоса.
                null
            }
        }
    }
}
