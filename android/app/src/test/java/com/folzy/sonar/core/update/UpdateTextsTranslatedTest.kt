package com.folzy.sonar.core.update

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import java.io.File
import kotlin.test.assertTrue
import org.junit.Test

/** Тексты обновления Android уходят на экран через `t(…)` / `tn(…)`: каждый обязан быть в словарях всех языков. */
class UpdateTextsTranslatedTest {
    private val needTranslation = listOf(
        // экраны
        "Обновления", "Обновление", "Доступно", "Доступно обновление", "Автообновление", "Проверять автоматически",
        "При запуске и раз в 6 часов", "Что нового", "Пока пусто: сборки появятся здесь, когда их объявят.", "для Android",
        "Канал", "Только мне", "Свежие сборки CI", "Бета", "Раньше всех, могут быть сырыми", "Для всех", "Выпущенные сборки",
        "Обновить до {label}", "Текущая", "Новая", "ОБЯЗАТЕЛЬНОЕ ОБНОВЛЕНИЕ", "Проверить обновления", "Открыть настройки",
        "Повторить", "Отменить", "Добавлено", "Изменено", "Исправлено", "Удалено", "УСТАНОВЛЕНА", "Позже",
        "Подробнее", "Обновить",
        // статус и стадии
        "Проверяю обновления…", "Ещё не проверял", "Актуальная версия", "Доступна {label}", "Не удалось проверить: {reason}",
        "Разреши установку из Sonar",
        "Android спрашивает один раз: включи «Установка неизвестных приложений» для Sonar и вернись сюда.",
        "Загрузка обновления · {percent}", "Загрузка обновления…", "{received} из {total}",
        "Подтверди установку в окне Android",
        "Нажми «Установить»: Sonar закроется и откроется уже новой версией. Любимые и настройки сохранятся.",
        "Не удалось обновить", "сборка {n}", "сборка {build}",
        // причины
        "Нет связи с сервером обновлений", "Объявленных сборок пока нет", "Сервер обновлений ответил {code}",
        "Сервер ответил непонятно", "Установка отменена", "Установку заблокировал телефон",
        "Сборка не подходит к установленному Sonar", "Файл обновления повреждён, скачай заново",
        "Не хватает места на телефоне", "Установка не удалась", "Не удалось передать сборку установщику", "Файл скачался не целиком",
        "Не удалось сохранить файл обновления", "Этой сборки в ленте больше нет, проверь обновления ещё раз",
        "Обновление отменено или заменено — проверь ещё раз",
        // каналы и их источники (docs/UPDATE_CHANNELS.md)
        "Релиз с сервера Sonar", "Бета-сборки владельца, нужен доступ и сервер Sonar",
        "Свежие сборки main прямо с GitHub, сервер Sonar не нужен", "Бета недоступна для этого аккаунта",
        "Не удалось проверить доступ к бете: сервер Sonar не отвечает",
        // «Только мне» с GitHub
        "Нет сети", "GitHub недоступен", "GitHub ответил {code}", "Лимит запросов GitHub: повтори через {minutes} мин",
        "На GitHub нет подходящих сборок", "Сборка с GitHub не прошла проверку — файл не установлен",
        "Сборка подписана другим ключом — файл не установлен", "GitHub не ответил вовремя",
        // офлайн и окно установщика
        "Офлайн-режим: проверка выключена", "Открыть установщик", "Установщик ждёт подтверждения",
        "Android не показал окно, пока Sonar был в фоне. Нажми «Открыть установщик».",
        // сводка
        "новая функция|новые функции|новых функций", "исправление|исправления|исправлений",
        "изменение|изменения|изменений", "выпуск|выпуска|выпусков",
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
    fun placeholdersSurviveTranslation() {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        val placeholder = Regex("\\{[a-z]+}")
        for (lang in Lang.translated) {
            val dictionary = I18n.parseDictionary(File(dir, "${lang.code}.json").inputStream())
            val broken = needTranslation.filter { key ->
                val translated = dictionary[key].orEmpty()
                placeholder.findAll(key).map { it.value }.toSet() != placeholder.findAll(translated).map { it.value }.toSet()
            }
            assertTrue(broken.isEmpty(), "${lang.code}: потеряны подстановки — $broken")
        }
    }
}
