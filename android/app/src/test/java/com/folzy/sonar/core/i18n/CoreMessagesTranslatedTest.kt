package com.folzy.sonar.core.i18n

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Каждый текст ошибки, который ядро отдаёт экрану (`ServiceError("…")`, `Unplayable(…, "…")`, `Poll.Failed("…")` и константы
 * с русским текстом в `core/{providers,net,model,storage}`), обязан быть в словарях всех языков: экран переводит его через
 * `t(message)`. Новая строка без перевода роняет этот тест. Строки с подстановкой (`$…`) сюда не попадают — их переводить
 * нельзя (ключ — готовый текст), для таких заводят отдельные статичные тексты.
 */
class CoreMessagesTranslatedTest {
    private val coreDir: File by lazy {
        val assets = File(requireNotNull(System.getProperty("sonar.assets")))
        File(assets.parentFile, "java/com/folzy/sonar/core")
    }

    private val patterns = listOf(
        Regex("""ServiceError\(\s*"([^"]*)""""),
        Regex("""Unplayable\(\s*FallbackReason\.\w+,\s*"([^"]*)""""),
        Regex("""Poll\.Failed\(\s*"([^"]*)""""),
        // константы с русским текстом; журнал и названия списков экрану как сообщение не уходят
        Regex("""const val (?!JOURNAL_)(?!\w*_TITLE\b)\w+ =\s*"([^"]*[А-Яа-яЁё][^"]*)""""),
    )

    private val scannedDirs = listOf("providers", "net", "model", "storage", "importer")

    /** Тексты из исходников ядра → в каком файле. Без подстановок (`$`). */
    private fun coreMessages(): Map<String, String> {
        val found = linkedMapOf<String, String>()
        for (dir in scannedDirs) {
            File(coreDir, dir).walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                // многострочный `const val X =\n "…"` тоже ловим: ищем по всему тексту файла
                val text = file.readText()
                for (pattern in patterns) {
                    for (match in pattern.findAll(text)) {
                        val message = match.groupValues[1]
                        if ('$' !in message) found.putIfAbsent(message, "$dir/${file.name}")
                    }
                }
            }
        }
        return found
    }

    @Test
    fun scanFindsKnownMessages() {
        // защита от тихого пустого списка: сменился путь или формат — тест не должен пройти вхолостую
        val messages = coreMessages().keys
        assertTrue("SoundCloud: вход устарел — войди в SoundCloud заново" in messages)
        assertTrue("Для лайков SoundCloud нужен OAuth-токен — Профиль → Сервисы" in messages)
        assertTrue(messages.size >= 30, "нашлось только ${messages.size} текстов")
    }

    @Test
    fun everyCoreMessageIsTranslatedToAllLanguages() {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        val messages = coreMessages()
        val missing = mutableListOf<String>()
        for (lang in Lang.translated) {
            val dictionary = File(dir, "${lang.code}.json").inputStream().use(I18n::parseDictionary)
            messages.forEach { (message, file) ->
                if (message !in dictionary) missing += "${lang.code}: «$message» ($file)"
            }
        }
        assertEquals(emptyList<String>(), missing, "нет перевода — добавь в android/i18n/extra.<язык>.json и запусти node gen-i18n.mjs")
    }
}
