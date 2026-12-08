package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.HttpStatus
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

// Вход в Яндекс Музыку «в один клик» по коду — порт `ios/Sonar/Core/Providers/YandexLogin.swift` и Windows
// (`login.rs` `yandex_device`, решение владельца 2026-11-16): OAuth device flow клиента Яндекс Музыки. Sonar показывает
// короткий код и открывает `ya.ru/device` в браузере, человек подтверждает — Sonar сам забирает токен `y0_…`.
// **Менять во всех местах: iOS, Windows, Android.** Отличие от iPhone одно — имя устройства («Sonar (Android)»).

object YandexLogin {
    /** client_id приложения Яндекс Музыки (так входят официальный клиент и yandex-music-api). */
    const val CLIENT_ID = "23cabbbdc6cd418abb4b39c32c41195d"

    /** Его публичный секрет (тот же, что в yandex-music-api) — для обмена кода устройства на токен. */
    const val CLIENT_SECRET = "53bc75238f0c4d08a118e51fe9203300"

    const val OAUTH = "https://oauth.yandex.ru"
    const val DEVICE_NAME = "Sonar (Android)"
    private const val EXPIRED = "Код устарел — нажми «Войти через Яндекс» ещё раз"
    private const val DEFAULT_URL = "https://ya.ru/device"
    private const val DEFAULT_EXPIRES_IN = 300
    private const val DEFAULT_INTERVAL = 5
    private const val MIN_INTERVAL = 2
    private const val SLOW_DOWN_STEP = 2
    private const val MILLIS_IN_SECOND = 1000L

    data class DeviceCode(
        val deviceCode: String,
        val userCode: String,
        val url: String,
        val expiresIn: Int,
        val interval: Int,
    )

    /** Ответ `/device/code` → код; нет кода — null. */
    fun parseDeviceCode(json: JsonElement): DeviceCode? {
        val device = json["device_code"].string ?: return null
        val user = json["user_code"].string ?: return null
        return DeviceCode(
            deviceCode = device,
            userCode = user,
            url = json["verification_url"].string ?: DEFAULT_URL,
            expiresIn = json["expires_in"].int ?: DEFAULT_EXPIRES_IN,
            interval = maxOf(MIN_INTERVAL, json["interval"].int ?: DEFAULT_INTERVAL),
        )
    }

    sealed interface Poll {
        data class Token(val token: String) : Poll

        data object Pending : Poll

        data object SlowDown : Poll

        data class Failed(val message: String) : Poll
    }

    /** Ответ `/token` при ожидании подтверждения. */
    fun parsePoll(json: JsonElement): Poll {
        json["access_token"].string?.takeIf { it.isNotEmpty() }?.let { return Poll.Token(it) }
        return when (val error = json["error"].string) {
            null, "authorization_pending" -> Poll.Pending
            "slow_down" -> Poll.SlowDown
            "expired_token" -> Poll.Failed(EXPIRED)
            "access_denied" -> Poll.Failed("Вход отменён")
            else -> Poll.Failed("Яндекс не пустил: $error")
        }
    }

    /** Ошибки ожидания приходят с кодом 400 — тело читаем в любом случае; не JSON — как пустой ответ. */
    private suspend fun post(url: String, form: List<Pair<String, String>>): JsonElement {
        val bytes = try {
            Http.data(Http.post(url, Http.form(form)))
        } catch (e: HttpStatus) {
            return runCatching { SonarJson.parseToJsonElement(e.body) }.getOrDefault(JsonNull)
        }
        val text = bytes.decodeToString()
        return if (text.isBlank()) JsonNull else SonarJson.parseToJsonElement(text)
    }

    suspend fun start(deviceId: String, oauthBase: String = OAUTH): DeviceCode {
        val json = post(
            "$oauthBase/device/code",
            listOf("client_id" to CLIENT_ID, "device_id" to deviceId, "device_name" to DEVICE_NAME),
        )
        return parseDeviceCode(json) ?: throw ServiceError("Яндекс: вход по коду сейчас недоступен — вставь токен")
    }

    /**
     * Ждёт подтверждения на ya.ru/device и возвращает токен. Отмена корутины — отмена входа. `now` (мс) и `pause` — для
     * тестов с виртуальным временем.
     */
    suspend fun waitToken(
        code: DeviceCode,
        oauthBase: String = OAUTH,
        now: () -> Long = System::currentTimeMillis,
        pause: suspend (millis: Long) -> Unit = { delay(it) },
    ): String {
        val deadline = now() + code.expiresIn * MILLIS_IN_SECOND
        var interval = code.interval
        while (true) {
            pause(interval * MILLIS_IN_SECOND)
            if (now() >= deadline) throw ServiceError(EXPIRED)
            val json = try {
                post(
                    "$oauthBase/token",
                    listOf(
                        "grant_type" to "device_code",
                        "code" to code.deviceCode,
                        "client_id" to CLIENT_ID,
                        "client_secret" to CLIENT_SECRET,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                continue // как `try?` у Swift: сеть моргнула — спрашиваем снова
            }
            when (val poll = parsePoll(json)) {
                is Poll.Token -> return poll.token
                Poll.Pending -> Unit
                Poll.SlowDown -> interval += SLOW_DOWN_STEP
                is Poll.Failed -> throw ServiceError(poll.message)
            }
        }
    }
}
