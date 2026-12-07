package com.folzy.sonar.core.i18n

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class I18nTest {
    private val tabs = listOf("Главная", "Медиатека", "Поиск", "Профиль")

    /** Настоящие словари из assets (путь задаёт app/build.gradle.kts). */
    private val real: I18n by lazy {
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        I18n.load { name -> File(dir, name).takeIf { it.exists() }?.inputStream() }
    }

    private fun small() = I18n(
        mapOf(
            Lang.En to mapOf("Привет" to "Hello", "навигация::Назад" to "Back", "Версия {version}" to "Version {version}"),
            Lang.Uk to mapOf("Привет" to "Привіт"),
        ),
    )

    @Test
    fun translatesToEnglish() {
        assertEquals("Library", real.translate("Медиатека", Lang.En))
        assertEquals("Hello", small().translate("Привет", Lang.En))
    }

    @Test
    fun returnsRussianWhenKeyIsMissing() {
        assertEquals("Нет такой строки", real.translate("Нет такой строки", Lang.En))
        assertEquals("Нет такой строки", real.translate("Нет такой строки", Lang.Uk))
    }

    @Test
    fun russianIsTheKeyItself() {
        assertEquals("Привет", small().translate("Привет", Lang.Ru))
    }

    @Test
    fun ukrainianFallsBackToRussianNotEnglish() {
        val i18n = small()
        assertEquals("Назад", i18n.translate("навигация::Назад", Lang.Uk))
    }

    @Test
    fun spanishFallsBackToEnglishThenRussian() {
        val i18n = small()
        assertEquals("Hello", i18n.translate("Привет", Lang.Es))
        assertEquals("Пока", i18n.translate("Пока", Lang.Es))
    }

    @Test
    fun contextPrefixIsHiddenInRussianAndFallback() {
        val i18n = small()
        assertEquals("Назад", i18n.translate("навигация::Назад", Lang.Ru))
        assertEquals("Back", i18n.translate("навигация::Назад", Lang.En))
        assertEquals("Вперёд", i18n.translate("навигация::Вперёд", Lang.En))
    }

    @Test
    fun fillsParams() {
        val i18n = small()
        assertEquals("Version 1.2", i18n.translate("Версия {version}", Lang.En, mapOf("version" to "1.2")))
        assertEquals("Версия 1.2", i18n.translate("Версия {version}", Lang.Ru, mapOf("version" to "1.2")))
        assertEquals("Version {other}", I18n.fill("Version {other}", mapOf("version" to "1")))
    }

    @Test
    fun parsesDictionaryFromStreamAndText() {
        val json = """{"Привет": "Hello", "Эмодзи": "❤ ok"}"""
        assertEquals("Hello", I18n.parseDictionary(json)["Привет"])
        assertEquals("❤ ok", I18n.parseDictionary(json.byteInputStream(Charsets.UTF_8))["Эмодзи"])
    }

    @Test
    fun missingDictionaryFileLeavesLanguageUntranslated() {
        val i18n = I18n.load { name -> if (name == "en.json") """{"Привет":"Hi"}""".byteInputStream() else null }
        assertEquals("Hi", i18n.translate("Привет", Lang.En))
        assertEquals("Привет", i18n.translate("Привет", Lang.Uk))
    }

    @Test
    fun tabTitlesExistInAllFiveLanguages() {
        for (lang in Lang.translated) {
            for (key in tabs) {
                val text = real.lookup(key, lang)
                assertNotNull(text, "нет «$key» в ${lang.code}")
            }
        }
    }

    @Test
    fun tabTitlesAreActuallyTranslated() {
        assertEquals(listOf("Home", "Library", "Search", "Profile"), tabs.map { real.translate(it, Lang.En) })
        assertEquals(listOf("Головна", "Медіатека", "Пошук", "Профіль"), tabs.map { real.translate(it, Lang.Uk) })
        assertEquals(listOf("Inicio", "Biblioteca", "Buscar", "Perfil"), tabs.map { real.translate(it, Lang.Es) })
        assertEquals(listOf("Start", "Mediathek", "Suche", "Profil"), tabs.map { real.translate(it, Lang.De) })
        assertEquals(listOf("Główna", "Biblioteka", "Szukaj", "Profil"), tabs.map { real.translate(it, Lang.Pl) })
    }

    @Test
    fun allFiveDictionariesAreLoadedAndLarge() {
        for (lang in Lang.translated) {
            val tr = real.translate("Профиль", lang)
            assertNotEquals("Профиль", tr, lang.code)
        }
        assertTrue(real.lookup("Медиатека", Lang.En) != null)
        assertNull(real.lookup("Нет такой строки", Lang.En))
    }

    @Test
    fun systemLanguagePicksFirstSupportedOrRussian() {
        assertEquals(Lang.Uk, Lang.fromTags(listOf("uk-UA", "en-US")))
        assertEquals(Lang.De, Lang.fromTags(listOf("fr-FR", "de_AT")))
        assertEquals(Lang.Ru, Lang.fromTags(listOf("fr-FR", "ja-JP")))
        assertEquals(Lang.Ru, Lang.fromTags(emptyList()))
    }

    @Test
    fun systemLanguageWalksWholeList() {
        assertEquals(Lang.Uk, Lang.fromTags(listOf("fr", "uk")))
        assertEquals(Lang.Ru, Lang.fromTags(listOf("fr")))
        assertEquals(Lang.En, Lang.fromTags(listOf("en-GB")))
    }

    @Test
    fun spanishOwnStringBeatsEnglish() {
        val i18n = I18n(
            mapOf(
                Lang.En to mapOf("Привет" to "Hello"),
                Lang.Es to mapOf("Привет" to "Hola"),
            ),
        )
        assertEquals("Hola", i18n.translate("Привет", Lang.Es))
    }

    @Test
    fun neededDictionariesAreOwnPlusEnglishForFallbackLanguages() {
        assertEquals(emptyList(), Lang.Ru.neededDictionaries)
        assertEquals(listOf(Lang.En), Lang.En.neededDictionaries)
        assertEquals(listOf(Lang.Uk), Lang.Uk.neededDictionaries)
        for (lang in listOf(Lang.Es, Lang.De, Lang.Pl)) assertEquals(listOf(lang, Lang.En), lang.neededDictionaries)
    }

    @Test
    fun loadOpensOnlyRequestedDictionaries() {
        val opened = mutableListOf<String>()
        val i18n = I18n.load(Lang.De.neededDictionaries) { name ->
            opened += name
            """{"Привет":"x"}""".byteInputStream()
        }
        assertEquals(listOf("de.json", "en.json"), opened)
        assertEquals("x", i18n.translate("Привет", Lang.De))
    }
}
