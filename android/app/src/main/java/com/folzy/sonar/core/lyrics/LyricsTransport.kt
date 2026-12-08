package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.Http
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

// Где искать текст (SPEC §3.7б, docs/LYRICS.md): свой текст Sonar → lrclib → Genius, всё прямо с телефона, без ключей.
// Порт `ios/Sonar/Core/Lyrics/LyricsSources.swift` (на ПК — `windows/src-tauri/src/lyrics/{mod,lrclib,genius}.rs`): те же
// шаги, пороги и запросы. **Менять во всех местах: ПК, iOS, Android.** Сеть — через `LyricsTransport` (по умолчанию —
// общий `Http.client`, сторож офлайна первым), чтобы порядок поиска проверялся тестами без сети.

/** Что ищем: исполнитель, название, длительность в секундах (0 — неизвестна). */
data class LyricsQuery(
    val artist: String,
    val title: String,
    val duration: Double,
    /** Ключ трека (`ref`) — для правил и памяти промахов (`LyricsRules`); пустой — без них. */
    val key: String = "",
) {
    companion object {
        fun of(track: Track): LyricsQuery =
            LyricsQuery(track.artist, track.title, track.durationMs / MS_PER_SECOND, track.ref)

        private const val MS_PER_SECOND = 1000.0
    }
}

/** Ошибка источника: HTTP-код и понятная причина. */
class LyricsSourceError(val status: Int, override val message: String) : Exception(message)

/** Один HTTP-ответ: код, тело, заголовки (ключи — в нижнем регистре). */
class LyricsResponse(val status: Int, val body: ByteArray, val headers: Map<String, String> = emptyMap()) {
    val text: String get() = body.decodeToString()

    val isSuccess: Boolean get() = status in 200..299
}

interface LyricsTransport {
    /** Сеть не ответила — `IOException`; любой код ответа — обычный [LyricsResponse]. */
    suspend fun send(request: Request, timeoutMs: Long): LyricsResponse
}

/** Общий клиент приложения (`Http.client`): в офлайне запрос падает с `OfflineException`, до сокета не доходит. */
class HttpLyricsTransport(private val client: OkHttpClient = Http.client) : LyricsTransport {
    override suspend fun send(request: Request, timeoutMs: Long): LyricsResponse =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use {
                                val headers = it.headers.names().associate { name -> name.lowercase() to (it.header(name) ?: "") }
                                LyricsResponse(it.code, it.body.bytes(), headers)
                            }
                        }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
}

/** Что умеет источник текстов — так его видит `LyricsStore` (в тестах — заглушка). */
interface LyricsProviding {
    /** `null` — текста нигде нет; исключение — сеть не ответила (не кэшировать как «нет»). */
    suspend fun find(query: LyricsQuery): Lyrics?

    /** «Найти заново»: забыть промахи по треку (варианты перезалива пробовать снова). */
    suspend fun recheck(key: String) = Unit

    /** Текст из кэша против своего текста Sonar на сервере: `null` — оставить как есть. */
    suspend fun recheckOwn(query: LyricsQuery, cached: Lyrics): Lyrics? = null
}
