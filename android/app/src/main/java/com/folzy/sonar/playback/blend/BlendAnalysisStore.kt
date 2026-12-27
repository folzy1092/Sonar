package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalyzeDeps
import com.folzy.sonar.core.blend.BlendAnalyzer
import com.folzy.sonar.core.downloads.DownloadSource
import com.folzy.sonar.core.downloads.HttpFileDownloader
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

// Хранилище и расчёт анализа сведения на Android (docs/BLEND.md §4.1, §13) — порт `BlendAnalysisStore`
// из `ios/Sonar/Playback/BlendAnalysisStore.swift` ↔ `windows/src-tauri/src/blend.rs` (+ `analyze.svelte.ts`); менять во
// всех местах. То, что `BlendAnalyzeQueue` получает снаружи: готовый анализ — JSON по треку в `filesDir/blend/analysis/`
// (`BlendAnalysisFiles`). Расчёт: скачанный или кэшированный файл, иначе прямой поток трека (в офлайне — нет), декод
// в моно 11 025 Гц (`BlendDecoder`), дальше `BlendAnalyzer`. HLS SoundCloud склеивается в файл тем же путём, что
// «Скачать» (`MusicCore.downloadSource` + `HttpFileDownloader`), анализируется и остаётся в `BlendStitchCache` —
// со сведением дек играет его; HLS других сервисов — нет, там обычный кроссфейд.
// Сеть — только через `Http.client` (`HttpFileDownloader`): сторож офлайна первым в цепочке; сверх него — проверка
// `isOffline` до запроса, чтобы не ходить за ссылкой. Файлы — на `io`, расчёт — на `cpu`.

/** Что нужно хранилищу от остального приложения: ссылки на треки, склейка, декод. Подмена — для тестов. */
class BlendAnalysisSources(
    /** Скачанный или кэшированный файл трека (`DownloadStore` → `WaveCache`). */
    val localFile: (ref: String) -> File?,
    /** Поток трека с резервом (`MusicCore.playable`). */
    val stream: suspend (Track) -> StreamSource,
    /** Откуда скачать трек файлом (`MusicCore.downloadSource`). */
    val downloadSource: suspend (ref: String) -> DownloadSource,
    val files: HttpFileDownloader,
)

interface BlendAnalysisBackend {
    fun networkChanged() {}

    /** Зависимости очереди анализа. */
    val deps: BlendAnalyzeDeps

    /** Есть ли у трека файл: скачанный, кэшированный или склеенный. */
    fun hasFile(ref: String): Boolean

    /** Анализ уже есть, а склеенного файла нет — только склеить, для игры. */
    suspend fun prefetchStitch(track: Track)

    /** Стереть анализы и склеенные файлы с диска. */
    fun clear()

    /** Убрать временные файлы, оставшиеся от прошлого запуска (убили процесс посреди анализа); новее [olderThanMs] — не трогать. */
    fun cleanTemp(olderThanMs: Long) {}
}

class BlendAnalysisStore(
    private val directory: File,
    private val stitches: BlendStitchCache,
    /** Куда складывать временные файлы (рядом с кэшем склейки — одна файловая система). */
    private val tempDirectory: File,
    private val sources: BlendAnalysisSources,
    private val trackOf: (ref: String) -> Track?,
    private val decoder: BlendDecoder = MediaCodecBlendDecoder(),
    private val analyzer: ((mono: FloatArray, ref: String) -> BlendAnalysis)? = null,
    private val isOffline: () -> Boolean = { OfflineFlag.isOn },
    private val mayDownload: () -> Boolean = { true },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val cpu: CoroutineDispatcher = Dispatchers.Default,
) : BlendAnalysisBackend {
    override val deps: BlendAnalyzeDeps = BlendAnalyzeDeps(
        load = { refs -> withContext(io) { BlendAnalysisFiles.read(refs, directory) } },
        compute = { ref -> StitchReaders.reading(ref) { computeFor(ref) } },
        save = { analysis -> withContext(io) { BlendAnalysisFiles.write(analysis, directory) } },
    )

    override fun hasFile(ref: String): Boolean = sources.localFile(ref) != null || stitches.localFile(ref) != null

    override fun clear() {
        BlendAnalysisFiles.clear(directory)
        stitches.clear()
    }

    override fun cleanTemp(olderThanMs: Long) {
        val files = tempDirectory.listFiles() ?: return
        for (file in files) if (file.lastModified() < olderThanMs) file.delete()
    }

    private suspend fun computeFor(ref: String): BlendAnalysis {
        val track = trackOf(ref) ?: throw BlendAnalysisException(BlendAnalysisError.NO_TRACK)
        val own = sources.localFile(ref) ?: withContext(io) { stitches.localFile(ref) }
        return compute(track, own)
    }

    private val connections = ConcurrentHashMap.newKeySet<Job>()
    private class NetworkUnavailable : CancellationException()
    private val files = sources.files.checkingBytes { bytes ->
        requireNetwork()
        if (bytes !in 0..BlendAnalysisFiles.MAX_DOWNLOAD_BYTES) throw BlendAnalysisException(BlendAnalysisError.TOO_BIG)
    }

    private fun requireNetwork() {
        if (isOffline() || !mayDownload()) throw BlendAnalysisException(BlendAnalysisError.OFFLINE)
    }

    /** Отменяем только сетевую часть, включая открытое соединение, без вмешательства в местные файлы. */
    override fun networkChanged() {
        if (isOffline() || !mayDownload()) connections.forEach { it.cancel(NetworkUnavailable()) }
    }

    private suspend fun <T> online(block: suspend () -> T): T = try {
        coroutineScope {
            val job = coroutineContext.job
            connections.add(job)
            try {
                requireNetwork()
                block().also { requireNetwork() }
            } finally {
                connections.remove(job)
            }
        }
    } catch (e: NetworkUnavailable) {
        currentCoroutineContext().ensureActive()
        throw BlendAnalysisException(BlendAnalysisError.OFFLINE)
    }

    suspend fun compute(track: Track, local: File?): BlendAnalysis {
        if (local != null) return analyze(local, track.ref)
        requireNetwork()
        if (BlendAnalysisFiles.isTooLong(track.durationMs)) throw BlendAnalysisException(BlendAnalysisError.TOO_LONG)
        val playable = online { sources.stream(track) }
        return when (val fetch = BlendAnalysisFetch.of(playable, track.ref)) {
            is BlendAnalysisFetch.Local -> analyze(fetch.file, track.ref)
            is BlendAnalysisFetch.Direct -> {
                val temp = download(fetch.url)
                try {
                    analyze(temp, track.ref)
                } finally {
                    deleteQuietly(temp)
                }
            }
            // склеенный файл не стираем: со сведением дек играет его, а не поток (`BlendStitchCache`)
            BlendAnalysisFetch.Stitch -> analyze(stitched(track.ref), track.ref)
            BlendAnalysisFetch.Unsupported -> throw BlendAnalysisException(BlendAnalysisError.HLS)
        }
    }

    /**
     * Анализ уже есть, а склеенного файла нет — только склеить, для игры. HLS ли трек, говорит сервис: прямой файл
     * и так играет как есть, склеивать нечего. Сбой не страшен — игра пойдёт потоком.
     */
    override suspend fun prefetchStitch(track: Track) {
        if (isOffline() || !mayDownload() || BlendAnalysisFiles.isTooLong(track.durationMs)) return
        val playable = try {
            online { sources.stream(track) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        if (BlendAnalysisFetch.of(playable, track.ref) != BlendAnalysisFetch.Stitch) return
        try {
            stitched(track.ref)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // как на iPhone: `try?`
        }
    }

    /** Склеить HLS SoundCloud и положить в кэш склеенных; не легло — временный файл стирается. */
    suspend fun stitched(ref: String): File {
        val temp = stitch(ref)
        return try {
            withContext(io) {
                requireNetwork()
                stitches.put(ref, temp)
            }
        } finally {
            deleteQuietly(temp)
        }
    }

    /** HLS SoundCloud → временный файл: источник и склейка — те же, что у «Скачать» (прямой mp3 и Яндекс-двойник первыми). */
    private suspend fun stitch(ref: String): File {
        val source = online { sources.downloadSource(ref) }
        val file = tempFile(source.fileExtension)
        try {
            online { files.fetch(source, file) }
        } catch (e: Exception) {
            deleteQuietly(file)
            throw e
        }
        return file
    }

    private suspend fun download(url: String): File {
        requireNetwork()
        val ext = url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").takeIf { it in EXTENSIONS } ?: "mp3"
        val file = tempFile(ext)
        try {
            online { files.download(url, file) }
        } catch (e: Exception) {
            deleteQuietly(file)
            throw e
        }
        return file
    }

    /** Временный файл стираем и при отмене — иначе он останется в кэше насовсем. */
    private suspend fun deleteQuietly(file: File) {
        withContext(NonCancellable + io) { file.delete() }
    }

    private fun tempFile(extension: String): File {
        tempDirectory.mkdirs()
        return File(tempDirectory, "blend-${UUID.randomUUID()}.$extension")
    }

    /** Загрузки могут перекрываться, но только один трек занимает декодер и буферы PCM. */
    private val decoderSlot = Semaphore(1)

    suspend fun analyze(file: File, ref: String): BlendAnalysis = decoderSlot.withPermit {
        val mono = decoder.decodeMono(file)
        if (mono.isEmpty()) throw BlendAnalysisException(BlendAnalysisError.DECODE)
        withContext(cpu) {
            val context = currentCoroutineContext()
            context.ensureActive()
            analyzer?.invoke(mono, ref) ?: BlendAnalyzer.analyze(mono, ref) { context.ensureActive() }
        }
    }

    private companion object {
        val EXTENSIONS = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "mp4")
    }
}
