package com.folzy.sonar.core.i18n

import android.content.res.AssetManager
import android.os.LocaleList
import java.io.InputStream
import java.util.Locale
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

// Языки интерфейса — как iPhone (`ios/Sonar/Core/I18n/I18n.swift`) и ПК (`windows/src/i18n`): русский, English,
// Українська, Español, Deutsch, Polski. Ключ перевода — **сама русская строка**: `t("Добрый вечер")`. Нет перевода
// в украинском — показывается русская; в испанском, немецком и польском — английская, а нет и её — русская.
// Подстановки — `t("Версия {version}", mapOf("version" to v))`. Контекст — `"навигация::Назад"`: по-русски видно
// «Назад», в словаре свой перевод.
// Словари — `assets/i18n/<язык>.json`, их делает `android/scripts/gen-i18n.mjs` из `windows/src/i18n/<язык>/*.ts`
// и `android/i18n/extra.<язык>.json` (строки, которых нет на ПК; главнее). Руками JSON не править.
// Язык — первый из списка языков системы, который у нас есть, иначе русский; пересчитывается при создании активити.
// Грузятся только нужный язык и английский для отката (es / de / pl). Явный general.language действует в окне, сервисе, уведомлениях и виджете.

enum class Lang(val code: String) {
    Ru("ru"),
    En("en"),
    Uk("uk"),
    Es("es"),
    De("de"),
    Pl("pl"),
    ;

    /** Недостающая строка берётся из английского (а не из русского) — es / de / pl. */
    val fallsBackToEnglish: Boolean get() = this == Es || this == De || this == Pl

    /** Словари, которые нужны этому языку: свой и, при откате на английский, английский. У русского — никаких. */
    val neededDictionaries: List<Lang>
        get() = when {
            this == Ru -> emptyList()
            fallsBackToEnglish -> listOf(this, En)
            else -> listOf(this)
        }

    companion object {
        /** Языки со словарями (русский — сами ключи). */
        val translated: List<Lang> = listOf(En, Uk, Es, De, Pl)

        /** Первый из предпочитаемых языков (теги `uk-UA`, `de_AT`), если он наш, иначе русский. Как iOS `Lang.system`. */
        fun fromTags(preferred: List<String>): Lang {
            for (tag in preferred) {
                val code = tag.split('-', '_').firstOrNull().orEmpty().lowercase(Locale.ROOT)
                entries.firstOrNull { it.code == code }?.let { return it }
            }
            return Ru
        }
    }
}

class I18n(private val dictionaries: Map<Lang, Map<String, String>>) {

    /** Своя строка языка или, у es / de / pl, английская. */
    fun lookup(key: String, lang: Lang): String? {
        dictionaries[lang]?.get(key)?.let { return it }
        if (lang.fallsBackToEnglish) return dictionaries[Lang.En]?.get(key)
        return null
    }

    /** Перевод строки (ключ — русский текст, можно с контекстом `контекст::Текст`). */
    fun translate(ru: String, lang: Lang, params: Map<String, String> = emptyMap()): String {
        val plain = ru.substringAfter(CONTEXT_SEPARATOR, ru)
        val text = if (lang == Lang.Ru) plain else lookup(ru, lang) ?: plain
        return fill(text, params)
    }

    companion object {
        private const val CONTEXT_SEPARATOR = "::"
        private val json = Json { ignoreUnknownKeys = true }
        private val dictionarySerializer = MapSerializer(String.serializer(), String.serializer())

        /** Словарь из текста JSON `{"русская строка": "перевод"}`. */
        fun parseDictionary(text: String): Map<String, String> = json.decodeFromString(dictionarySerializer, text)

        /** Словарь из потока (закрывает его). Без Android-контекста — тестируется на JVM. */
        fun parseDictionary(stream: InputStream): Map<String, String> =
            parseDictionary(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })

        /** Словари указанных языков через `open("en.json")`; нет файла — язык без словаря (русские строки). */
        fun load(languages: List<Lang> = Lang.translated, open: (fileName: String) -> InputStream?): I18n = I18n(
            languages.mapNotNull { lang ->
                open("${lang.code}.json")?.let { lang to parseDictionary(it) }
            }.toMap(),
        )

        /** `{name}` → значение; неизвестные остаются как есть. */
        fun fill(text: String, params: Map<String, String>): String {
            if (params.isEmpty() || '{' !in text) return text
            var out = text
            for ((key, value) in params) out = out.replace("{$key}", value)
            return out
        }

        /** Выбранный язык и его словари лежат вместе: читатель не увидит новый язык со старыми словарями. */
        private class Installed(val lang: Lang, val i18n: I18n)

        @Volatile
        private var current = Installed(Lang.Ru, I18n(emptyMap()))

        val lang: Lang get() = current.lang

        /** Теги языков системы по порядку предпочтения (`LocaleList.getDefault()`). */
        private fun systemTags(): List<String> {
            val list = LocaleList.getDefault()
            return (0 until list.size()).map { list[it].toLanguageTag() }
        }

        /** Выбрать язык и загрузить его словари из assets; звать при создании активити — язык системы мог смениться. */
        fun install(assets: AssetManager, preferred: List<String> = systemTags()) {
            val lang = Lang.fromTags(preferred)
            val i18n = load(lang.neededDictionaries) { name -> runCatching { assets.open("i18n/$name") }.getOrNull() }
            current = Installed(lang, i18n)
        }

        /**
         * Язык и словари стоят и совпадают с языком системы — ничего не делать. Для тех, у кого нет окна (виджет): окно ставит
         * язык при создании, а виджет мог обновиться раньше или после смены языка системы.
         */
        const val LANGUAGE_KEY = "general.language"
        private fun preferredFor(context: android.content.Context): List<String> {
            val chosen = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getString(LANGUAGE_KEY, null)
            return if (Lang.entries.any { it.code == chosen }) listOfNotNull(chosen) else systemTags()
        }
        fun install(context: android.content.Context) = install(context.assets, preferredFor(context))
        fun ensureInstalled(context: android.content.Context) {
            val preferred = preferredFor(context)
            if (current.lang != Lang.fromTags(preferred)) install(context.assets, preferred)
        }

        fun translate(ru: String, params: Map<String, String> = emptyMap()): String {
            val installed = current
            return installed.i18n.translate(ru, installed.lang, params)
        }
    }
}

/** Перевод строки интерфейса: `t("Общее")`, `t("Версия {version}", mapOf("version" to "0.1.0"))`. */
fun t(ru: String, params: Map<String, String> = emptyMap()): String = I18n.translate(ru, params)
