package com.folzy.sonar.core.providers

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.net.HttpStatus
import com.folzy.sonar.core.net.OfflineException
import com.folzy.sonar.core.storage.SecretStoreException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException

// Ошибка запроса к сервису → короткая причина человеческим языком, с кодом, если он есть (решение владельца
// 2026-12-06: приложение всегда говорит, почему трек или плейлист не загрузился). Порт
// `ios/Sonar/Core/Providers/ServiceErrorText.swift`; на ПК те же формулировки — `windows/src/lib/service-error.ts`.
// **Менять во всех местах: iOS, Windows, Android** (таблицы случаев в `ServiceErrorTextTests`, `service-error.test.ts`
// и `ServiceErrorTextTest.kt` одинаковые).
//
// Откуда берём причину, по порядку:
// 1. Сетевая ошибка (и та, что лежит внутри чужой, например у плеера): нет сети, таймаут.
// 2. Код HTTP: из `HttpStatus` или из текста ошибки сервиса («… (HTTP 404)», так их собирает `ServiceError.http`).
// 3. У ошибок с готовым текстом без кода (`ServiceError`, `Unplayable`) — этот текст как есть.
//    `APIError` (сервер Sonar) добавится с A4.
// 4. Остальное — «Ошибка: описание».
//
// У причин из пунктов 1–2 впереди название сервиса («SoundCloud: …»), если оно известно.
// Сопоставление с iPhone: `URLError` notConnectedToInternet / networkConnectionLost → `OfflineException`, `UnknownHostException`,
// `SocketException`; timedOut → `InterruptedIOException` (в нём и `SocketTimeoutException`, и таймаут вызова OkHttp). У Android
// нет «кода системы» в описании — в «Ошибка: …» только текст.
object ServiceErrorText {
    /** Что не загрузилось: трек или список (плейлист, альбом). «Удалено по жалобе правообладателя» — только про трек. */
    enum class Subject { Track, List }

    /** Строка словаря (ключ — русский текст), подстановки `{code}` / `{reason}` и сервис, чьё имя идёт впереди. */
    data class Line(
        val key: String,
        val params: Map<String, String> = emptyMap(),
        val service: Service? = null,
    )

    const val OFFLINE = "Нет сети"
    const val TIMED_OUT = "Сервис не ответил вовремя"
    const val NOT_FOUND = "Не найдено: удалено или закрыто"
    const val REMOVED_SOUNDCLOUD = "удалено — возможно, по жалобе правообладателя (HTTP 404)"
    const val TOKEN_REJECTED = "токен не подошёл или устарел (HTTP 401)"
    const val NO_ACCESS = "Нет доступа (HTTP {code})"
    const val NEED_SUBSCRIPTION = "Нужна подписка сервиса (HTTP 402)"
    const val RATE_LIMITED = "Сервис ограничил запросы (HTTP 429), попробуй позже"
    const val UNAVAILABLE = "Сервис недоступен (HTTP {code})"
    const val GEO_BLOCKED = "недоступно в твоей стране (HTTP 451)"
    const val GENERIC = "Ошибка: {reason}"

    /** Все строки с кодом и без — для проверки переводов. */
    val ALL_KEYS: List<String> = listOf(
        OFFLINE, TIMED_OUT, NOT_FOUND, REMOVED_SOUNDCLOUD, TOKEN_REJECTED, NO_ACCESS, NEED_SUBSCRIPTION,
        RATE_LIMITED, UNAVAILABLE, GEO_BLOCKED, GENERIC,
    )

    private const val HTTP_MARK = "HTTP "
    private const val CODE_DIGITS = 3
    private const val MAX_LAYERS = 4
    private const val TOO_MANY = 429
    private const val SERVER_ERRORS = 500
    private val TEMPORARY =
        setOf(Spotify.TOTP_STALE, Spotify.GQL_STALE, Spotify.UNREACHABLE, SoundCloud.UNVERIFIED, SecretStoreException.MESSAGE)
    private val russian = I18n(emptyMap())

    /** Причина по-русски (журнал, тесты); для экрана — `text`, она ещё и переводит. */
    fun describe(error: Throwable, service: Service? = null, subject: Subject = Subject.Track): String {
        val found = line(error, service, subject)
        return withService(found.service?.info?.name, russian.translate(found.key, Lang.Ru, found.params))
    }

    /** Причина на языке интерфейса — для тоста плеера и карточки «не открылось». */
    fun text(error: Throwable, service: Service? = null, subject: Subject = Subject.Track): String {
        val found = line(error, service, subject)
        return withService(found.service?.let { t(it.info.name) }, t(found.key, found.params))
    }

    /** `service` — чьё имя ставим впереди; у SoundCloud и вида `Track` 404 значит «удалён по жалобе правообладателя». */
    fun line(error: Throwable, service: Service? = null, subject: Subject = Subject.Track): Line {
        val layers = chain(error)
        for (layer in layers) network(layer, service)?.let { return it }
        val status = layers.firstNotNullOfOrNull { (it as? HttpStatus)?.code } ?: statusIn(error.message.orEmpty())
        if (status != null) return http(status, service, subject)
        if (error is ServiceError || error is Unplayable) {
            val message = error.message.orEmpty()
            if (message.isNotEmpty()) return Line(message)
        }
        return Line(GENERIC, mapOf("reason" to reason(error)))
    }

    /**
     * Временный сбой, который ничего не говорит о самом ключе: нет связи, 429 или 5xx, у Spotify сменилась защита
     * веб-плеера, ключ не записался на этом телефоне. Те же правила — `is_temporary` на ПК и `isTemporary` на iPhone.
     */
    fun isTemporary(error: Throwable): Boolean {
        val layers = chain(error)
        val status = layers.firstNotNullOfOrNull { (it as? HttpStatus)?.code } ?: statusIn(error.message.orEmpty())
        if (status != null) return status == TOO_MANY || status >= SERVER_ERRORS
        return layers.any { it is IOException || it.message in TEMPORARY }
    }

    /** Код HTTP из текста вроде «SoundCloud: не найдено (HTTP 404)» или «HTTP 401»: три цифры после «HTTP ». */
    fun statusIn(text: String): Int? {
        val start = text.indexOf(HTTP_MARK).takeIf { it >= 0 } ?: return null
        val digits = text.substring(start + HTTP_MARK.length).takeWhile { it in '0'..'9' }
        return if (digits.length == CODE_DIGITS) digits.toInt() else null
    }

    // region Внутри

    private fun withService(name: String?, body: String): String = name?.let { "$it: $body" } ?: body

    private fun http(status: Int, service: Service?, subject: Subject): Line {
        val code = status.toString()
        return when (status) {
            404 -> Line(if (subject == Subject.Track && service == Service.Soundcloud) REMOVED_SOUNDCLOUD else NOT_FOUND, service = service)
            402 -> Line(NEED_SUBSCRIPTION, service = service)
            401 -> Line(TOKEN_REJECTED, service = service)
            403 -> Line(NO_ACCESS, mapOf("code" to code), service)
            429 -> Line(RATE_LIMITED, service = service)
            451 -> Line(GEO_BLOCKED, service = service)
            in 500..599 -> Line(UNAVAILABLE, mapOf("code" to code), service)
            else -> Line(GENERIC, mapOf("reason" to "HTTP $code"), service)
        }
    }

    /** null — сеть ни при чём, эта ошибка не про неё (её причину возьмём из кода или описания). */
    private fun network(error: Throwable, service: Service?): Line? = when (error) {
        is OfflineException, is UnknownHostException, is SocketException -> Line(OFFLINE, service = service)
        is InterruptedIOException -> Line(TIMED_OUT, service = service)
        else -> null
    }

    /** Ошибка и то, что лежит внутри неё (`cause`): плеер прячет сетевую причину там. */
    private fun chain(error: Throwable): List<Throwable> {
        val out = mutableListOf<Throwable>()
        var current: Throwable? = error
        while (current != null && out.size < MAX_LAYERS) {
            out += current
            current = current.cause?.takeIf { it !== current }
        }
        return out
    }

    /** Описание ошибки; нет текста — имя типа. */
    private fun reason(error: Throwable): String = error.message?.takeIf { it.isNotEmpty() } ?: error::class.java.simpleName

    // endregion
}
