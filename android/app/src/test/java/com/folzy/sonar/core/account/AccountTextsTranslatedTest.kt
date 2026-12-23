package com.folzy.sonar.core.account

import com.folzy.sonar.core.net.SonarNetworkCheck
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** Тексты `ApiError` и причины сбоя сети уходят на экран через `t(…)`: каждый обязан быть в словарях всех языков. */
class AccountTextsTranslatedTest {
    private val needTranslation = listOf(
        "Проверить подключение", SonarNetworkCheck.ONLINE, SonarNetworkCheck.BOTH_UNKNOWN,
        SonarNetworkCheck.ONLY_SONAR, SonarNetworkCheck.ONLY_SONAR_RU, SonarNetworkCheck.UNEXPECTED,
        SonarNetworkCheck.RETRY, SonarNetworkCheck.REQUEST_FAILED,
        ApiError.SERVER_SETTINGS_HINT, ApiError.CONNECTION_HINT, ApiError.OFFLINE_HINT, ApiError.TLS_HINT, ApiError.NO_NETWORK_HINT, ApiError.SERVER_RESPONSE_HINT,
        "Не удалось загрузить данные. Попробуй еще раз.",
        "Не удалось выполнить действие. Попробуй еще раз.",
        "Не удалось отправить журнал. Попробуй еще раз.",
        "Сервер Sonar недоступен",
        "Нет связи с сервером Sonar",
        "Сервер ответил непонятно",
        "Неверный адрес сервера",
        "Сессия закончилась — войди заново",
        "Слишком много попыток, попробуй позже",
        "Сервер Sonar сейчас недоступен",
        "Ошибка сервера ({status})",
        "офлайн-режим",
        "таймаут",
        "нет соединения с узлом",
        "связь оборвалась",
        "ошибка TLS",
        "сбой сети",
    )

    @Test
    fun everyTextIsInAllDictionaries() {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        for (lang in Lang.translated) {
            val dictionary = I18n.parseDictionary(File(dir, "${lang.code}.json").inputStream())
            val missing = needTranslation.filter { dictionary[it].isNullOrBlank() }
            assertTrue(missing.isEmpty(), "${lang.code}: нет перевода — $missing")
        }
    }

    @Test
    fun listCoversEveryTextTheCodeProduces() {
        val produced = listOf(
            ApiError.serverOff.message,
            ApiError.network("x").message,
            ApiError.badResponse.message,
            ApiError.badUrl.message,
            ApiError.fromResponse(401, "").message,
            ApiError.fromResponse(429, "").message,
            ApiError.fromResponse(502, "").message,
            ApiError.fromResponse(418, "").message,
        )
        assertEquals(emptyList(), produced.filter { it !in needTranslation })
        val reasons = listOf(
            com.folzy.sonar.core.net.OfflineException(),
            java.net.UnknownHostException(),
            java.net.ConnectException(),
            javax.net.ssl.SSLException("x"),
            java.net.SocketTimeoutException(),
            java.net.SocketException(),
            java.io.IOException(),
        ).map { ApiError.reasonOf(it) }
        // «DNS» одинаково на всех языках — отдельного перевода не требует
        assertEquals(emptyList(), reasons.filter { it != "DNS" && it !in needTranslation })
    }
}
