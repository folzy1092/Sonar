package com.folzy.sonar.core.account

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
import com.folzy.sonar.core.net.OfflineException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

// HTTP к серверу Sonar — порт `ios/Sonar/Core/Account/APIClient.swift` (на ПК — `Core::sonar()`,
// `windows/src-tauri/src/services.rs`): JSON в обе стороны, `Authorization: Bearer <session>`, ошибка сервера всегда
// `{"error": {"code", "message"}}` (docs/API.md, начало). **Коды, тексты и правила «сессии больше нет» менять во всех
// местах: iOS, Windows, Android.**
//
// Сессия у Sonar одна и долгоживущая: `{session, user}` при входе (docs/API.md §1), refresh-токена на сервере нет,
// как нет и `/auth/refresh`. 401 (отозвана) или 403 `account_banned` (заблокирован) — сессии больше нет: клиент стирает её
// в `SessionVault` и один раз зовёт `onSessionEnded` (как `AccountStore.sessionEnded` на iPhone). Параллельные запросы
// с одним и тем же токеном, получившие 401 вместе, дают ровно одно событие.
//
// Сеть — только через `Http.client` (сторож офлайна первым в цепочке); свой клиент для сервера — его `newBuilder()`.

/** Ошибка запроса к серверу Sonar. `message` и `detail` — русские ключи словаря: на экран — `text()` / `t(detail)`. */
class ApiError(
    val status: Int,
    val code: String,
    override val message: String,
    /** Только у `account_banned`: до какого момента (мс Unix), `null` — навсегда. */
    val until: Long? = null,
    val reason: String? = null,
    /** Только у `network`: что именно не вышло («таймаут», «DNS» …), чтобы «Нет связи» не прятало причину. */
    val detail: String? = null,
    /** Подстановки `{name}` в `message` (текст без подстановок, как у сервера, — пусто). */
    val messageParams: Map<String, String> = emptyMap(),
) : Exception(message) {

    enum class Kind {
        /** Сервер выключен или нет адреса. */
        SERVER_OFF,

        /** Не дошли до сервера: нет сети, офлайн-режим, таймаут, TLS. */
        NETWORK,

        /** 401 — сессию отозвали. */
        UNAUTHORIZED,

        /** 403 `account_banned`. */
        BANNED,

        /** 2xx, но тело не разобрать. */
        BAD_RESPONSE,

        /** Остальные 4xx — с текстом сервера (неверный пароль, логин занят, лимит). */
        CLIENT,

        /** 5xx — сервер или прокси лежит. */
        SERVER,
    }

    val kind: Kind
        get() = when {
            code == SERVER_OFF_CODE -> Kind.SERVER_OFF
            code == NETWORK_CODE -> Kind.NETWORK
            isBanned -> Kind.BANNED
            status == 401 -> Kind.UNAUTHORIZED
            code == BAD_RESPONSE_CODE -> Kind.BAD_RESPONSE
            status >= 500 -> Kind.SERVER
            else -> Kind.CLIENT
        }

    val isUnauthorized: Boolean get() = status == 401

    /** `403 account_banned` — аккаунт заблокирован (docs/API.md §1 «Блокировка»). */
    val isBanned: Boolean get() = status == 403 && code == BANNED_CODE

    /** Сессии больше нет: её отозвали (401) или аккаунт заблокирован (403) — приложение выходит само. */
    val endsSession: Boolean get() = isUnauthorized || isBanned

    /** Текст для экрана на языке интерфейса. */
    fun text(): String = t(message, messageParams)

    companion object {
        const val SERVER_OFF_CODE = "server_off"
        const val NETWORK_CODE = "network"
        const val BAD_RESPONSE_CODE = "bad_response"
        const val BANNED_CODE = "account_banned"

        /** Своя сессия моложе 24 ч — другие завершать рано (`DELETE /me/devices/{id}`). */
        const val SESSION_TOO_NEW_CODE = "session_too_new"

        const val CONNECTION_HINT = "Не удалось связаться с сервером Sonar. Проверь интернет или попробуй другую сеть."
        const val SERVER_RESPONSE_HINT = "Сервер Sonar ответил с ошибкой. Попробуй позже."
        const val OFFLINE_HINT = "Включен офлайн-режим Sonar. Для подключения отключи его в настройках."
        const val NO_NETWORK_HINT = "Sonar не видит доступной сети. Подключись к Wi-Fi или мобильной сети."
        const val TLS_HINT = "Не удалось установить защищенное соединение с Sonar. Проверь дату и время на устройстве."
        const val SERVER_SETTINGS_HINT = "Проверь настройки подключения к серверу Sonar."

        val serverOff: ApiError get() = ApiError(0, SERVER_OFF_CODE, SERVER_SETTINGS_HINT)

        fun network(detail: String, noActiveNetwork: Boolean = false): ApiError = ApiError(0, NETWORK_CODE, when {
            detail == "офлайн-режим" -> OFFLINE_HINT
            detail == "ошибка TLS" -> TLS_HINT
            noActiveNetwork -> NO_NETWORK_HINT
            else -> CONNECTION_HINT
        }, detail = detail)

        val badResponse: ApiError get() = ApiError(200, BAD_RESPONSE_CODE, "Сервер ответил непонятно")

        val badUrl: ApiError get() = ApiError(0, "bad_url", "Неверный адрес сервера")

        /** Ошибка по ответу не 2xx: конверт сервера, а если его нет (прокси, 502) — текст по коду. */
        fun fromResponse(status: Int, body: String): ApiError {
            val error: JsonElement = runCatching { SonarJson.parseToJsonElement(body) }.getOrNull()?.get("error") ?: JsonNull
            val code = error["code"].string
            val message = error["message"].string
            if (code != null && message != null) {
                return ApiError(status, code, message, until = error["until"].long, reason = error["reason"].string)
            }
            return when {
                status == 401 -> ApiError(status, "http_401", "Сессия закончилась — войди заново")
                status == 429 -> ApiError(status, "http_429", "Слишком много попыток, попробуй позже")
                status >= 500 -> ApiError(status, "http_$status", SERVER_RESPONSE_HINT)
                else -> ApiError(status, "http_$status", "Ошибка сервера ({status})", messageParams = mapOf("status" to "$status"))
            }
        }

        /** Короткая причина сетевого сбоя для экрана входа (ключ словаря). Как `APIClient.reason(of:)` на iPhone, но без кода системы. */
        fun reasonOf(error: Throwable): String = when (error) {
            is OfflineException -> "офлайн-режим"
            is UnknownHostException -> "DNS"
            is ConnectException -> "нет соединения с узлом"
            is SSLException -> "ошибка TLS"
            is InterruptedIOException -> "таймаут"
            is SocketException -> "связь оборвалась"
            else -> "сбой сети"
        }
    }
}

/** Адрес API: настройка `server.url`, иначе адрес по умолчанию (iPhone — Info.plist `SonarAPIBaseURL`). */
object ServerAddress {
    const val DEFAULT = "https://try-sonar.ru/api"

    /** Пусто — адрес по умолчанию; не http(s) или без хоста — `null` (сервер считается выключенным). Хвостовой `/` убирается. */
    fun resolve(custom: String?): String? {
        val raw = custom?.trim().orEmpty().ifEmpty { DEFAULT }.removeSuffix("/")
        val url = raw.toHttpUrlOrNull() ?: return null
        return if (url.host.isNotEmpty()) raw else null
    }
}

/** Страница списка: элементы и курсор следующей (`null` — последняя). Курсор — как есть: `after=50` и `before=<ts>:<id>` одинаково строки. */
class Page<T>(val items: List<T>, val next: String?)

/** Клиент сети для сервера: свой диспетчер (офлайн обрывает только запросы к серверу) и без пула соединений. */
internal object ApiHttp {
    private const val READ_TIMEOUT_SECONDS = 15L

    /**
     * Новое соединение на каждый запрос: из России соединение с зарубежным хостингом замерзает после ~16 КБ (2026-12),
     * и замёрзшее keep-alive тянуло бы за собой следующие запросы. Как `Core::sonar()` на ПК и своя `URLSession` на запрос
     * на iPhone.
     */
    val client: OkHttpClient by lazy {
        Http.client.newBuilder()
            .dispatcher(Dispatcher())
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * HTTP к серверу Sonar. Адрес и токен берутся при каждом запросе (настройку и вход можно менять на ходу).
 * Не 2xx — [ApiError]; сети нет — [ApiError] с `network` и причиной в `detail`.
 */
class ApiClient(
    private val vault: SessionVault,
    private val baseUrl: () -> String? = { ServerAddress.resolve(null) },
    private val client: OkHttpClient = ApiHttp.client,
    private val noActiveNetwork: () -> Boolean = { false },
    private val onSessionEnded: (ApiError) -> Unit = {},
) {
    private val endLock = Any()
    internal fun currentBase(): String? = baseUrl()

    /** Отвечает ли сервер (`GET /health`, без сессии). Ворота входа встают только когда да: упавший сервер не запирает приложение. */
    suspend fun ping(): Boolean = healthFailure() == null

    /** Same call as ping(), but keep its outcome for the account screen. Never sends the session. */
    internal suspend fun healthFailure(): ApiError? = try {
        execute("GET", "health", authorized = false)
        null
    } catch (error: ApiError) {
        error
    }

    /** Запрос с ответом-JSON. */
    suspend fun <T> send(
        method: String,
        path: String,
        response: KSerializer<T>,
        query: List<Pair<String, String>> = emptyList(),
        body: JsonElement? = null,
    ): T {
        val bytes = execute(method, path, query, body = body)
        return try {
            SonarJson.decodeFromString(response, bytes.decodeToString())
        } catch (_: IllegalArgumentException) {
            throw ApiError.badResponse
        }
    }

    /** The onboarding event is tied to the account that started it, not to whichever account is current
     * after a suspension or account switch. Never persist/pass the token outside this process. */
    internal suspend fun <T> sendForSession(method: String, path: String, response: KSerializer<T>, expectedSession: String,
                                            body: JsonElement? = null, query: List<Pair<String, String>> = emptyList()): T {
        val bytes = execute(method, path, query, body = body, expectedSession = expectedSession)
        return try { SonarJson.decodeFromString(response, bytes.decodeToString()) }
        catch (_: IllegalArgumentException) { throw ApiError.badResponse }
    }

    /** A write without a response body, bound to the session that initiated it. */
    internal suspend fun callForSession(method: String, path: String, expectedSession: String) {
        execute(method, path, expectedSession = expectedSession)
    }

    /** Runtime decision: the guest request must not pick up a login which happened after dispatch. */
    internal suspend fun installedBuildAccess(number: Int, expectedSession: String?): com.folzy.sonar.core.update.BuildAccessReply {
        val bytes = execute("GET", "updates/access/android/$number", authorized = expectedSession != null,
                            expectedSession = expectedSession)
        return SonarJson.decodeFromString(com.folzy.sonar.core.update.BuildAccessReply.serializer(), bytes.decodeToString())
    }

    /** Запрос с ответом как есть — разбирает вызывающий (большие ответы, свои конверты). */
    suspend fun data(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        body: JsonElement? = null,
    ): ByteArray = execute(method, path, query, headers, body)

    /** Запрос без тела ответа (`204`). */
    suspend fun call(method: String, path: String, body: JsonElement? = null) {
        execute(method, path, body = body)
    }

    /** Одна страница списка: элементы лежат в `itemsKey`, курсор следующей — в `nextKey` (число или строка). */
    suspend fun <T> getPage(
        path: String,
        item: KSerializer<T>,
        query: List<Pair<String, String>> = emptyList(),
        itemsKey: String = "items",
        nextKey: String = "next",
    ): Page<T> {
        val json = try {
            SonarJson.parseToJsonElement(execute("GET", path, query).decodeToString())
        } catch (_: IllegalArgumentException) {
            throw ApiError.badResponse
        }
        val items = try {
            SonarJson.decodeFromJsonElement(ListSerializer(item), json[itemsKey])
        } catch (_: IllegalArgumentException) {
            throw ApiError.badResponse
        }
        val next = (json[nextKey] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotEmpty() }
        return Page(items, next)
    }

    private suspend fun execute(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        body: JsonElement? = null,
        authorized: Boolean = true,
        expectedSession: String? = null,
    ): ByteArray {
        val token = if (authorized) vault.token else null
        if (expectedSession != null && token != expectedSession) throw kotlinx.coroutines.CancellationException("Account changed")
        val request = buildRequest(method, path, query, headers, body, token)
        try {
            return Http.data(request, client)
        } catch (status: HttpStatus) {
            val error = ApiError.fromResponse(status.code, status.body)
            if (token != null && error.endsSession) endSession(token, error)
            throw error
        } catch (io: IOException) {
            throw ApiError.network(ApiError.reasonOf(io), noActiveNetwork = noActiveNetwork())
        }
    }

    /**
     * Сессию с токеном `usedToken` отозвали. Стираем её, если она всё ещё текущая: пока шёл запрос, могли выйти или войти
     * заново — тогда чужой 401 новую сессию не трогает. Событие — только тому, кто стёр.
     */
    private fun endSession(usedToken: String, error: ApiError) {
        val cleared = synchronized(endLock) {
            if (vault.token != usedToken) {
                false
            } else {
                vault.clear()
                true
            }
        }
        if (cleared) onSessionEnded(error)
    }

    private fun buildRequest(
        method: String,
        path: String,
        query: List<Pair<String, String>>,
        headers: Map<String, String>,
        body: JsonElement?,
        token: String?,
    ): Request {
        val base = baseUrl() ?: throw ApiError.serverOff
        val root: HttpUrl = base.toHttpUrlOrNull() ?: throw ApiError.badUrl
        val url = root.newBuilder().addPathSegments(path.trim('/')).apply {
            query.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        if (token != null) builder.header("Authorization", "Bearer $token")
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.method(method, requestBody(method, body)).build()
    }

    private fun requestBody(method: String, body: JsonElement?): RequestBody? = when {
        body != null -> SonarJson.encodeToString(JsonElement.serializer(), body).toRequestBody(JSON_MEDIA_TYPE)
        method in METHODS_WITH_BODY -> ByteArray(0).toRequestBody()
        else -> null
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val METHODS_WITH_BODY = setOf("POST", "PUT", "PATCH")

        /** Тело запроса из любого `@Serializable` значения. */
        fun <B> encode(serializer: KSerializer<B>, value: B): JsonElement = SonarJson.encodeToJsonElement(serializer, value)

        /** Тело из пар ключ → значение (быстрые запросы вроде `{old_password, new_password}`). */
        fun obj(vararg fields: Pair<String, JsonElement>): JsonObject = JsonObject(mapOf(*fields))

        /** Оборвать все идущие запросы к серверу (включили офлайн-режим) — как `APIClient.cancelAll()` на iPhone. */
        fun cancelAll() {
            ApiHttp.client.dispatcher.cancelAll()
        }

        /** Страницы подряд, пока сервер отдаёт курсор. Тот же курсор дважды или больше [MAX_PAGES] — сервер ходит по кругу. */
        suspend fun <T> collectPages(maxPages: Int = MAX_PAGES, fetch: suspend (cursor: String?) -> Page<T>): List<T> {
            val all = mutableListOf<T>()
            val seen = mutableSetOf<String>()
            var cursor: String? = null
            repeat(maxPages) {
                val page = fetch(cursor)
                all += page.items
                val next = page.next ?: return all
                if (!seen.add(next)) throw ApiError.badResponse
                cursor = next
            }
            throw ApiError.badResponse
        }

        const val MAX_PAGES = 200
    }
}
