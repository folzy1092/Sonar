package com.folzy.sonar.core.net

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

// Сеть Android-приложения — порт `ios/Sonar/Core/Providers/HTTP.swift` и сторожа офлайна `ios/Sonar/Core/Offline/`
// (`OfflineGuard`, `Net.configuration`, `OfflineFlag`) — менять во всех местах: iOS, Android (на ПК — `offline`).
// Один общий `OkHttpClient` на всё приложение: свои клиенты — только `Http.client.newBuilder()`, чтобы сторож
// офлайна остался первым в цепочке (как `Net.configuration` на iPhone). Сервер Sonar аудио не трогает: сюда идут запросы
// к сервисам и к серверу, играет устройство со своего IP.

/** Флаг офлайн-режима (`general.offline`, `docs/OFFLINE.md` §4): читают потоки сети, пишет только `OfflineMode` (A7). */
object OfflineFlag {
    private val on = MutableStateFlow(false)
    private val blockedFlow = MutableStateFlow(0)

    val state: StateFlow<Boolean> = on.asStateFlow()

    val isOn: Boolean get() = on.value

    /** Сколько запросов сторож не пустил в сеть с последнего включения — потоком: счётчик в «Общих» живёт при открытом экране. */
    val blockedState: StateFlow<Int> = blockedFlow.asStateFlow()

    val blocked: Int get() = blockedFlow.value

    fun set(isOn: Boolean) {
        if (!isOn) blockedFlow.value = 0
        on.value = isOn
    }

    fun noteBlocked() {
        blockedFlow.update { it + 1 }
    }
}

/** Запрос не пошёл в сеть, потому что включён офлайн-режим. `IOException` — OkHttp не роняет приложение, а отдаёт ошибку вызова. */
class OfflineException : IOException(OFFLINE_MESSAGE) {
    companion object {
        const val OFFLINE_MESSAGE = "Нет сети"
    }
}

/** Сторож «ни байта в сеть» (`docs/OFFLINE.md` §5): в офлайне любой запрос падает с `OfflineException`, до сокета не доходит. */
object OfflineGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (OfflineFlag.isOn) {
            OfflineFlag.noteBlocked()
            throw OfflineException()
        }
        return chain.proceed(chain.request())
    }
}

/** Ответ не 2xx: код и начало тела. В понятную ошибку сервиса — `toServiceError(service)`. */
class HttpStatus(val code: Int, val body: String) : Exception("HTTP $code") {
    fun toServiceError(service: String): ServiceError = ServiceError.http(service, code)
}

object Http {
    const val BROWSER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    /** Десктопный браузер: сайты вроде soundcloud.com с мобильным агентом уводят на мобильную версию без нужных скриптов. */
    const val DESKTOP_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    private const val CONNECT_TIMEOUT_SECONDS = 15L
    private const val READ_TIMEOUT_SECONDS = 30L
    private const val CALL_TIMEOUT_SECONDS = 60L
    private const val ERROR_BODY_LIMIT = 8_192
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    /** Единственный клиент приложения. */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor(OfflineGuard)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /** Адрес с параметрами; «+» в значениях кодируется (`%2B`), чтобы сервер не прочитал его как пробел. */
    fun url(base: String, query: List<Pair<String, String>> = emptyList()): HttpUrl {
        val parsed = base.toHttpUrlOrNull() ?: throw ServiceError("Неверный адрес: $base")
        if (query.isEmpty()) return parsed
        return parsed.newBuilder().apply { query.forEach { (name, value) -> addQueryParameter(name, value) } }.build()
    }

    /** Тело `application/x-www-form-urlencoded`. */
    fun form(fields: List<Pair<String, String>>): FormBody =
        FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()

    fun get(base: String, query: List<Pair<String, String>> = emptyList(), headers: Map<String, String> = emptyMap()): Request =
        Request.Builder().url(url(base, query)).withHeaders(headers).get().build()

    fun post(base: String, body: RequestBody, headers: Map<String, String> = emptyMap(), query: List<Pair<String, String>> = emptyList()): Request =
        Request.Builder().url(url(base, query)).withHeaders(headers).post(body).build()

    /**
     * Тело ответа; не 2xx — `HttpStatus`, нет сети в офлайне — `OfflineException`. Отмена корутины режет сам вызов
     * (`Call.cancel`). Вызов идёт на потоках OkHttp (`enqueue`), поэтому поток вызывающего не блокируется.
     */
    suspend fun data(request: Request, client: OkHttpClient = Http.client): ByteArray =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use {
                                val bytes = it.body.bytes()
                                if (!it.isSuccessful) throw HttpStatus(it.code, bytes.decodeToString().take(ERROR_BODY_LIMIT))
                                bytes
                            }
                        }
                        continuation.resumeWith(result)
                    }
                },
            )
        }

    suspend fun getJson(
        base: String,
        query: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        client: OkHttpClient = Http.client,
    ): JsonElement = parse(data(get(base, query, headers), client))

    suspend fun postJson(
        base: String,
        body: JsonElement,
        headers: Map<String, String> = emptyMap(),
        query: List<Pair<String, String>> = emptyList(),
        client: OkHttpClient = Http.client,
    ): JsonElement {
        val requestBody = SonarJson.encodeToString(JsonElement.serializer(), body).toRequestBody(JSON_MEDIA_TYPE)
        return parse(data(post(base, requestBody, headers, query), client))
    }

    suspend fun postForm(
        base: String,
        fields: List<Pair<String, String>>,
        headers: Map<String, String> = emptyMap(),
        client: OkHttpClient = Http.client,
    ): JsonElement = parse(data(post(base, form(fields), headers), client))

    private fun parse(bytes: ByteArray): JsonElement {
        val text = bytes.decodeToString()
        return if (text.isBlank()) JsonNull else SonarJson.parseToJsonElement(text)
    }

    private fun Request.Builder.withHeaders(headers: Map<String, String>): Request.Builder {
        headers.forEach { (name, value) -> header(name, value) }
        return this
    }
}
