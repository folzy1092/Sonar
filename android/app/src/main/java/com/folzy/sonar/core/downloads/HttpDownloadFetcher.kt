package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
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
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Порт `FileDownloader` (`ios/Sonar/Core/Storage/DownloadStore.swift`) и `CoreDownloadFetcher` с `fetchHLS`
// (`ios/Sonar/Core/Providers/MusicCore+Shared.swift`) — **менять в обоих местах: iOS и Android.** Файл качается потоком
// через общий `Http.client` (сторож офлайна первым в цепочке: в офлайне запрос не уходит в сеть), без WorkManager —
// очередь живёт, пока живёт процесс (`DownloadStore.resume()` при старте). Отмена корутины рвёт вызов (`Call.cancel`).
// HLS SoundCloud (`docs/OFFLINE.md` §8.1, как ПК `cache_hls`) склеивается в один файл: init fMP4 (если есть) и куски
// подряд; мастер-плейлист — первый вариант; шифрованный и MPEG-TS — «Этот трек нельзя скачать».
// Не перенесено: куски GVideo для YouTube Music (A9).

/** Скачивание файла и склейка HLS поверх `OkHttpClient` (в тестах — `MockWebServer`). */
class HttpFileDownloader(
    private val client: OkHttpClient = DEFAULT_CLIENT,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Скачать [url] в [destination]; [progress] — 0…1 (известна длина ответа). Оборвалось — файл удаляется. */
    suspend fun download(url: String, destination: File, progress: (Double) -> Unit = {}) {
        destination.parentFile?.mkdirs()
        try {
            destination.outputStream().buffered().use { out -> copy(url, out) { done, total -> progress(done / total) } }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    /** Источник целиком: HLS — склейкой, остальное — как обычный файл. */
    suspend fun fetch(source: DownloadSource, destination: File, progress: (Double) -> Unit = {}) {
        if (source.isHls) fetchHls(source.url, destination, progress) else download(source.url, destination, progress)
    }

    suspend fun fetchHls(url: String, destination: File, progress: (Double) -> Unit = {}) {
        var playlist = playlist(url)
        if (playlist is HLSPlaylist.Variant) playlist = playlist(playlist.url)
        val parts = when (playlist) {
            is HLSPlaylist.Mp3 -> playlist.segments
            is HLSPlaylist.Fmp4 -> listOf(playlist.initial) + playlist.segments
            is HLSPlaylist.Variant, null -> emptyList()
        }
        if (parts.isEmpty()) throw ServiceError(CANNOT_DOWNLOAD)
        destination.parentFile?.mkdirs()
        try {
            destination.outputStream().buffered().use { out ->
                for ((index, segment) in parts.withIndex()) {
                    copy(segment, out) { done, total -> progress((index + done / total) / parts.size) }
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

    private fun request(url: String) = Http.get(url, headers = mapOf("User-Agent" to Http.BROWSER_AGENT))

    /** Тело ответа [url] — в [out]. Не 2xx — `HttpStatus`; длина неизвестна — прогресса нет. */
    private suspend fun copy(url: String, out: OutputStream, onBytes: (done: Double, total: Double) -> Unit) {
        val call = client.newCall(request(url))
        withContext(io) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) throw HttpStatus(response.code, "")
                        val total = response.body.contentLength().toDouble()
                        val buffer = ByteArray(BUFFER_BYTES)
                        var done = 0L
                        response.body.byteStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                done += read
                                if (total > 0) onBytes(done.toDouble(), total)
                            }
                        }
                        if (total > 0 && done < total) throw IOException("файл скачался не целиком")
                    }
                    continuation.resume(Unit)
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                }
            }
        }
    }

    companion object {
        private const val BUFFER_BYTES = 64 * 1024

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
