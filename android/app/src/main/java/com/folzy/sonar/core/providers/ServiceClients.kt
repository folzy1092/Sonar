package com.folzy.sonar.core.providers

import com.folzy.sonar.core.net.Http
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

// Фабрики клиентов сервисов для `MusicCore` — вынесены из `MusicCore.kt`, чтобы файл не рос. Зеркало: у iPhone клиенты
// создаёт сам `MusicCore.swift`, у ПК — `services.rs`.

/**
 * Как ядро создаёт клиентов сервисов и ходит за чужими ключами. Подмена нужна тестам (MockWebServer вместо настоящих
 * адресов); приложение берёт значения по умолчанию.
 */
class ServiceClients(
    val soundCloud: (SoundCloudCreds) -> SoundCloud = { SoundCloud(it.clientId, it.oauthToken) },
    val yandex: (String) -> Yandex = { Yandex(it) },
    /** YouTube Music: с cookie входа или гостем (`null`). */
    val youtube: (YouTubeCreds?) -> YouTube = { YouTube(it) },
    /** `visitorData` гостя YouTube Music. */
    val youTubeVisitor: suspend () -> String = { YouTube.visitorData() },
    /** Spotify: ключ `sp_dc` и общий кэш токена (Spotify не в `Service`: потока нет, играет резерв). */
    val spotify: (SpotifyCreds, SpotifyTokens) -> Spotify = { creds, tokens -> Spotify(creds, tokens) },
    /** Публичный client_id с soundcloud.com. */
    val publicClientId: suspend () -> String = { SoundCloud.publicClientId() },
    /** Куда привёл переход по адресу (короткие ссылки SoundCloud). */
    val landedUrl: suspend (String) -> String = { followRedirects(it) },
)

private const val REDIRECT_TIMEOUT_SECONDS = 15L

/**
 * Адрес, на который привёл переход по `url`: тело страницы не читаем — хватает заголовков (как `bytes.task.cancel()` на iPhone).
 * Клиент — общий `Http.client` (сторож офлайна первым в цепочке).
 */
internal suspend fun followRedirects(url: String): String = suspendCancellableCoroutine { continuation ->
    val call = Http.client.newCall(Http.get(url, headers = mapOf("User-Agent" to Http.DESKTOP_AGENT)))
    call.timeout().timeout(REDIRECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val landed = response.request.url.toString()
                response.close()
                continuation.resumeWith(Result.success(landed))
            }
        },
    )
}

