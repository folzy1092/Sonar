package com.folzy.sonar.core.providers

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.net.HttpStatus
import com.folzy.sonar.core.net.OfflineException
import com.folzy.sonar.core.providers.ServiceErrorText.Subject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServiceErrorTextTest {
    private fun ru(error: Throwable, service: Service? = null, subject: Subject = Subject.Track): String =
        ServiceErrorText.describe(error, service, subject)

    private class Row(
        val name: String,
        val error: Throwable,
        val service: Service,
        val subject: Subject,
        val expected: String,
    )

    /** Общая таблица с ПК и iPhone: те же случаи и ожидания — `service-error.test.ts` (`table`), `ServiceErrorTextTests.swift`. */
    @Test
    fun tableSharedWithWindowsAndIos() {
        val removed = "SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)"
        val table = listOf(
            Row("404 SoundCloud, трек", ServiceError.http("SoundCloud", 404), Service.Soundcloud, Subject.Track, removed),
            Row("404 SoundCloud, список", ServiceError.http("SoundCloud", 404), Service.Soundcloud, Subject.List, "SoundCloud: Не найдено: удалено или закрыто"),
            Row("404 Яндекс, трек", ServiceError.http("Яндекс Музыка", 404), Service.Yandex, Subject.Track, "Яндекс Музыка: Не найдено: удалено или закрыто"),
            Row("404 Яндекс, список", ServiceError.http("Яндекс Музыка", 404), Service.Yandex, Subject.List, "Яндекс Музыка: Не найдено: удалено или закрыто"),
            Row("401", ServiceError.http("YouTube Music", 401), Service.Youtube, Subject.Track, "YouTube Music: токен не подошёл или устарел (HTTP 401)"),
            Row("403", ServiceError.http("Яндекс Музыка", 403), Service.Yandex, Subject.Track, "Яндекс Музыка: Нет доступа (HTTP 403)"),
            Row("402", ServiceError.http("Яндекс Музыка", 402), Service.Yandex, Subject.Track, "Яндекс Музыка: Нужна подписка сервиса (HTTP 402)"),
            Row("429", ServiceError.http("SoundCloud", 429), Service.Soundcloud, Subject.Track, "SoundCloud: Сервис ограничил запросы (HTTP 429), попробуй позже"),
            Row("451", ServiceError.http("Яндекс Музыка", 451), Service.Yandex, Subject.Track, "Яндекс Музыка: недоступно в твоей стране (HTTP 451)"),
            Row("503", ServiceError.http("YouTube Music", 503), Service.Youtube, Subject.Track, "YouTube Music: Сервис недоступен (HTTP 503)"),
            Row("500", ServiceError.http("SoundCloud", 500), Service.Soundcloud, Subject.List, "SoundCloud: Сервис недоступен (HTTP 500)"),
            Row("другой код", ServiceError.http("Яндекс Музыка", 418), Service.Yandex, Subject.Track, "Яндекс Музыка: Ошибка: HTTP 418"),
            Row("нет сети", OfflineException(), Service.Soundcloud, Subject.Track, "SoundCloud: Нет сети"),
            Row("таймаут", SocketTimeoutException("timeout"), Service.Youtube, Subject.Track, "YouTube Music: Сервис не ответил вовремя"),
        )
        for (row in table) assertEquals(row.expected, ru(row.error, row.service, row.subject), row.name)
    }

    @Test
    fun httpStatusFromTheClientIsRead() {
        assertEquals("Яндекс Музыка: Нет доступа (HTTP 403)", ru(HttpStatus(403, ""), Service.Yandex))
        assertEquals(
            "SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)",
            ru(HttpStatus(404, "nope"), Service.Soundcloud),
        )
    }

    @Test
    fun withoutServiceNoPrefix() {
        assertEquals("Не найдено: удалено или закрыто", ru(ServiceError.http("Яндекс Музыка", 404)))
        assertEquals("Нет доступа (HTTP 403)", ru(ServiceError.http("Яндекс Музыка", 403)))
        assertEquals("Нет сети", ru(ConnectException("Network is unreachable")))
        assertEquals("Нет сети", ru(UnknownHostException("api.music.yandex.net")))
        assertEquals("Сервис не ответил вовремя", ru(SocketTimeoutException()))
        assertEquals("Сервис не ответил вовремя", ru(java.io.InterruptedIOException("timeout")))
    }

    @Test
    fun codeFromPlainText() {
        assertEquals("SoundCloud: Не найдено: удалено или закрыто", ru(ServiceError("SoundCloud: HTTP 404"), Service.Soundcloud, Subject.List))
        assertEquals("Сервис недоступен (HTTP 502)", ru(ServiceError("сервер ответил ошибкой (HTTP 502)")))
        assertNull(ServiceErrorText.statusIn("HTTP 40"))
        assertNull(ServiceErrorText.statusIn("без кода"))
        assertEquals(401, ServiceErrorText.statusIn("HTTP 401"))
    }

    /** Плеер прячет сетевую причину внутри своей ошибки. */
    @Test
    fun underlyingErrorsOfPlayer() {
        val timeout = RuntimeException("Source error", SocketTimeoutException())
        assertEquals("Сервис не ответил вовремя", ru(timeout))
        val notFound = RuntimeException("Source error", IOException("bad status", HttpStatus(404, "")))
        assertEquals("Яндекс Музыка: Не найдено: удалено или закрыто", ru(notFound, Service.Yandex))
        assertEquals("SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)", ru(notFound, Service.Soundcloud))
        assertEquals("Нет доступа (HTTP 403)", ru(IOException("x", HttpStatus(403, ""))))
    }

    @Test
    fun readyMessageKeptAndUnknownDescribed() {
        assertEquals("Нет в офлайне — скачай трек, пока есть сеть", ru(ServiceError("Нет в офлайне — скачай трек, пока есть сеть")))
        assertEquals(
            "Яндекс Музыка: нет mp3 для этого трека",
            ru(Unplayable(FallbackReason.Unavailable, "Яндекс Музыка: нет mp3 для этого трека")),
        )
        assertEquals("Ошибка: Boom", ru(IllegalStateException("Boom")))
        assertEquals("Ошибка: IllegalStateException", ru(IllegalStateException()))
    }

    @Test
    fun cyclicCauseDoesNotHang() {
        val error = object : Exception("self") {
            override val cause: Throwable get() = this
        }
        assertEquals("Ошибка: self", ru(error))
    }

    @Test
    fun textKeepsPlaceholdersFilled() {
        // язык по умолчанию — русский: `text` тот же, что `describe`
        assertEquals("Яндекс Музыка: Сервис недоступен (HTTP 503)", ServiceErrorText.text(HttpStatus(503, ""), Service.Yandex))
    }

    @Test
    fun screenStringsTranslatedEverywhere() {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        val i18n = I18n.load { name -> File(dir, name).takeIf { it.exists() }?.inputStream() }
        for (lang in Lang.translated) {
            for (key in ServiceErrorText.ALL_KEYS) {
                val value = i18n.lookup(key, lang)
                assertNotNull(value, "$lang: $key")
                assertFalse(value.contains("—"), "$lang: $key")
                assertEquals(key.contains("{code}"), value.contains("{code}"), "$lang: $key")
                assertEquals(key.contains("{reason}"), value.contains("{reason}"), "$lang: $key")
            }
        }
        // сообщения провайдеров, которые идут на экран тем же путём (Яндекс и вход по коду)
        for (lang in Lang.translated) {
            assertTrue(i18n.lookup("Яндекс: вход по коду сейчас недоступен — вставь токен", lang) != null, "$lang: вход по коду")
        }
    }
}
