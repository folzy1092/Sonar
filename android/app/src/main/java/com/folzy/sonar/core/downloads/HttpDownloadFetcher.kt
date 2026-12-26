package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
import com.folzy.sonar.core.providers.GVideo
import com.folzy.sonar.core.providers.MusicCore
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Порт `FileDownloader` (`ios/Sonar/Core/Storage/DownloadStore.swift`) и `CoreDownloadFetcher` с `fetchHLS`
// (`ios/Sonar/Core/Providers/MusicCore+Shared.swift`) — **менять в обоих местах: iOS и Android.** Файл качается потоком
// через общий `Http.client` (сторож офлайна первым в цепочке: в офлайне запрос не уходит в сеть), без WorkManager —
// очередь живёт, пока живёт процесс (`DownloadStore.resume()` при старте). Отмена корутины рвёт вызов (`Call.cancel`).
// HLS SoundCloud (`docs/OFFLINE.md` §8.1, как ПК `cache_hls`) склеивается в один файл: init fMP4 (если есть) и куски
// подряд; мастер-плейлист — первый вариант; шифрованный и MPEG-TS — «Этот трек нельзя скачать».
// YouTube Music: без диапазона googlevideo режет скорость, поэтому файл с известной длиной (`clen` в ссылке) берётся кусками по
// `GVideo.CHUNK` (`Range: bytes=a-b`), как `fetchInChunks` на iPhone; неполный кусок — ошибка, недописанный файл удаляется.

/** Скачивание файла и склейка HLS поверх `OkHttpClient` (в тестах — `MockWebServer`). */
class HttpFileDownloader(
    private val client: OkHttpClient = DEFAULT_CLIENT,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Длина файла, если его надо брать кусками (googlevideo с `clen`); null — одним запросом. Подмена — для тестов. */
    private val chunkedLength: (String) -> Long? = { url -> if (GVideo.isGVideo(url)) GVideo.contentLength(url) else null },
    private val chunk: Long = GVideo.CHUNK,
    private val checkBytes: ((Long) -> Unit)? = null,
) {
    /** Ограничения конкретного потребителя, включая суммарный размер склейки и ответ без Content-Length. */
    internal fun checkingBytes(check: (Long) -> Unit) = HttpFileDownloader(client, io, chunkedLength, chunk, check)

    /** Скачать [url] в [destination]; [progress] — 0…1 (известна длина ответа). Оборвалось — файл удаляется. */
    suspend fun download(url: String, destination: File, progress: (Double) -> Unit = {}) {
        destination.parentFile?.mkdirs()
        try {
            during(DownloadPhase.Write) { destination.outputStream().buffered() }.use { out ->
                val total = chunkedLength(url)
                if (total != null) checkBytes?.invoke(total)
                if (total != null) copyInChunks(url, total, out, progress) else copy(url, out) { done, size -> progress(done / size) }
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    /** Файл [total] байт кусками по [chunk]: каждый — свой запрос с `Range`, подряд в [out]; неполный кусок — ошибка. */
    private suspend fun copyInChunks(url: String, total: Long, out: OutputStream, progress: (Double) -> Unit) {
        for (span in GVideo.spans(total, chunk)) {
            val before = span.first
            copy(url, out, range = span, expected = GVideo.length(span), before = before) { done, size ->
                progress((before + done / size * GVideo.length(span)) / total)
            }
            progress((span.last + 1.0) / total)
        }
    }

    /** Источник целиком: HLS — склейкой, остальное — как обычный файл. */
    suspend fun fetch(source: DownloadSource, destination: File, progress: (Double) -> Unit = {}) {
        if (source.isHls) {
            var manifest = true
            try {
                transferHls(source.url, destination, progress) { manifest = false }
            } catch (error: Exception) {
                during(if (manifest) DownloadPhase.Manifest else DownloadPhase.Segment) { throw error }
            }
        } else download(source.url, destination, progress)
    }

    suspend fun fetchHls(url: String, destination: File, progress: (Double) -> Unit = {}) {
        transferHls(url, destination, progress) {}
    }

    private suspend fun transferHls(url: String, destination: File, progress: (Double) -> Unit, onSegments: () -> Unit) {
        var playlist = playlist(url)
        if (playlist is HLSPlaylist.Variant) playlist = playlist(playlist.url)
        val parts = when (playlist) {
            is HLSPlaylist.Mp3 -> playlist.segments
            is HLSPlaylist.Fmp4 -> listOf(playlist.initial) + playlist.segments
            is HLSPlaylist.Variant, null -> emptyList()
        }
        if (parts.isEmpty()) throw ServiceError(CANNOT_DOWNLOAD)
        onSegments()
        destination.parentFile?.mkdirs()
        try {
            during(DownloadPhase.Write) { destination.outputStream().buffered() }.use { out ->
                var written = 0L
                for ((index, segment) in parts.withIndex()) {
                    written += copy(segment, out, before = written) { done, total -> progress((index + done / total) / parts.size) }
                    progress((index + 1.0) / parts.size)
                }
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    private suspend fun playlist(url: String): HLSPlaylist? {
        val text = Http.data(request(url), client).decodeToString()
        return HLSPlaylist.parse(text, url)
    }

    private fun request(url: String, range: LongRange? = null): Request {
        val headers = mutableMapOf("User-Agent" to Http.BROWSER_AGENT)
        if (range != null) headers["Range"] = GVideo.rangeHeader(range)
        return Http.get(url, headers = headers)
    }

    /**
     * Тело ответа [url] — в [out]. Не 2xx — `HttpStatus`; длина неизвестна — прогресса нет. [range] — один кусок (`Range`),
     * [expected] — сколько байт в нём должно прийти: меньше или больше — «файл скачался не целиком».
     */
    private suspend fun copy(
        url: String,
        out: OutputStream,
        range: LongRange? = null,
        expected: Long? = null,
        before: Long = 0,
        onBytes: (done: Double, total: Double) -> Unit,
    ): Long {
        checkBytes?.invoke(before)
        val call = client.newCall(request(url, range))
        return withContext(io) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    val written = call.execute().use { response ->
                        if (!response.isSuccessful) throw HttpStatus(response.code, "")
                        // кусок без 206 — CDN проигнорировал Range и шлёт файл целиком: не тянуть зря
                        if (range != null && response.code != HTTP_PARTIAL) throw HttpStatus(response.code, "")
                        val total = response.body.contentLength().toDouble()
                        if (total > 0) checkBytes?.invoke(before + total.toLong())
                        val buffer = ByteArray(BUFFER_BYTES)
                        var done = 0L
                        response.body.byteStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                checkBytes?.invoke(before + done + read)
                                during(DownloadPhase.Write) { out.write(buffer, 0, read) }
                                done += read
                                if (total > 0) onBytes(done.toDouble(), total)
                            }
                        }
                        if (total > 0 && done < total) throw IOException("файл скачался не целиком")
                        if (expected != null && done != expected) throw ServiceError(INCOMPLETE_YOUTUBE)
                        done
                    }
                    continuation.resume(written)
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                }
            }
        }
    }

    companion object {
        private const val BUFFER_BYTES = 64 * 1024
        private const val HTTP_PARTIAL = 206

        /** Кусок googlevideo пришёл не той длины (экран переводит текст через `t`). */
        const val INCOMPLETE_YOUTUBE = "YouTube Music: файл скачался не целиком"

        /** Общий клиент без общего лимита на вызов (60 с режут большой FLAC); таймаут на тишину остаётся. */
        val DEFAULT_CLIENT: OkHttpClient by lazy { Http.client.newBuilder().callTimeout(0, TimeUnit.SECONDS).build() }
    }
}

/** Загрузки через `MusicCore` (ссылка) и `HttpFileDownloader` (файл с прогрессом). */
class CoreDownloadFetcher(
    private val core: MusicCore,
    private val files: HttpFileDownloader = HttpFileDownloader(),
) : DownloadFetcher {
    override suspend fun source(track: Track): DownloadSource = core.downloadSource(track.ref)

    override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) {
        files.download(url, destination, progress)
    }

    override suspend fun fetch(source: DownloadSource, destination: File, progress: (Double) -> Unit) {
        files.fetch(source, destination, progress)
    }
}
