package com.folzy.sonar.features.settings

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SettingsDirectoryTest {
    @Test fun directoryOrderAndAllDistinctRoutes() {
        assertEquals(listOf("Аккаунт", "Интерфейс", "Плеер", "Сервисы", "Интеграции", "Сообщество", "Система"), SettingsEntry.groups.keys.toList())
        assertEquals(listOf(4, 2, 6, 4, 1, 1, 3), SettingsEntry.groups.values.map { it.size })
        assertEquals(21, SettingsEntry.groups.values.flatten().distinct().size)
        assertEquals(listOf(SettingsEntry.SoundCloud, SettingsEntry.Yandex, SettingsEntry.Youtube, SettingsEntry.Spotify), SettingsEntry.groups["Сервисы"])
    }
    @Test fun searchIndexesRealDescendantsNotJustTheirParent() {
        fun find(q: String) = SettingsEntry.find(q) { it }
        assertEquals(listOf(SettingsEntry.Audio, SettingsEntry.Privacy), find("сведЕние"))
        assertEquals(listOf(SettingsEntry.Queue), find("без сети"))
        assertEquals(listOf(SettingsEntry.General), find("СИНХРОНИЗАЦИЯ"))
        assertEquals(listOf(SettingsEntry.Audio), find("плеер эквалайзер"))
        assertEquals(emptyList(), find("___unknown"))
        assertEquals(emptyList(), find("    "))
        assertEquals(listOf(SettingsEntry.Look, SettingsEntry.PlayerView), find("стекло"))
    }
    @Test fun searchMatchesTheCurrentTranslationAndDisplaysTheControl() {
        val tr = { s: String -> mapOf("Эквалайзер" to "Equalizer", "Предпросмотр следующего" to "Next track preview")[s] ?: s }
        assertEquals(SettingsEntry.Audio, SettingsEntry.find("Equalizer", tr).single())
        assertEquals("Эквалайзер", SettingsEntry.matchTitle(SettingsEntry.Audio,"equal",tr))
        assertEquals(SettingsEntry.Queue, SettingsEntry.find("TRACK PREVIEW", tr).single())
        assertTrue(SettingsEntry.find("плеЕр", tr).isNotEmpty())
    }

    @Test fun controlsHaveOwnLabelsAndTargets() {
        fun hits(text: String) = SettingsEntry.search(text, { it })
        assertEquals("Только по Wi‑Fi", hits("wi-fi").first().label)
        assertEquals("Непрозрачность", hits("непрозрачность").first().label)
        assertEquals("Тактильный отклик", hits("вибрация").first().label)
        assertEquals(2, hits("тройной").single().section)
        assertEquals(5, hits("почему этот").single().section)
        assertEquals(listOf(0..2, 4..6), highlightRanges("Всё ВСЕ", "все"))
        assertTrue(hits("ё").size <= 12)
        assertEquals(listOf(1, 1), hits("свайп мини").map { it.section })
        assertEquals(listOf(4, 4), hits("свайп медиатека").map { it.section })
        assertEquals(listOf(5, 5), hits("свайп очередь").map { it.section })
        assertEquals(3, hits("нажатием на обложку").single().section)
        assertEquals(6, hits("экспорт").first().section)
        assertEquals(1, hits("скачивать любимые").first().section)
        assertEquals(4, hits("статистика запусков").first().section)
        assertTrue(hits(" — ").isEmpty())
        assertTrue(hits("сертификат для подписи").isEmpty())
    }

    @Test fun realGermanAndUkrainianChoicesAndGesturePaths() {
        fun hits(lang: String, query: String): List<SettingHit> {
            val file = java.io.File("src/main/assets/i18n/$lang.json")
            val translations = com.folzy.sonar.core.i18n.I18n.parseDictionary(file.readText())
            return SettingsEntry.search(query, { translations[it] ?: it })
        }
        assertEquals("Тёмная", hits("de", "Dunkel").first().label)
        assertEquals("Светлая", hits("de", "Hell").first().label)
        assertEquals(2, hits("de", "Klassik").first().section)
        assertEquals(4, hits("de", "Nach links wischen Mediathek").first().section)
        assertEquals("Светлая", hits("uk", "Світла").first().label)
        assertEquals("Как в системе", hits("uk", "Як у системі").first().label)
        assertEquals(2, hits("uk", "Класика").first().section)
        assertEquals(5, hits("uk", "Свайп ліворуч Черга").single().section)
        assertEquals(SettingsEntry.Mini, hits("uk", "Мініплеєр").first().pane)
        assertEquals(2, hits("de", "Сохранить как свой стиль").first().section)
        assertTrue(hits("uk", "username").first().profile)
        assertEquals(2, hits("de", "Größe des Cover-Caches").first().section)
        assertEquals(2, hits("uk", "Розмір кешу обкладинок").first().section)
    }
    @Test fun newRoutesOpenTheRightSection() {
        fun section(label: String) = SettingsEntry.search(label, { it }).first().section
        assertEquals(3, section("Вернуть плавно"))
        assertEquals(1, section("Бесшовное воспроизведение"))
        assertEquals(1, section("Вид сведения"))
        assertEquals(0, section("Резервный сервис"))
        assertEquals(5, section("Реакции друзей на твой трек"))
        assertEquals(2, section("Платформа"))
        assertEquals(3, section("Добавление"))
        assertEquals(6, section("Авто похожие"))
        assertEquals(3, section("Размер кэша треков"))
        for (label in listOf("Реакции друзей на твой трек", "Сообщения в Telegram, когда Sonar закрыт")) {
            assertTrue(SettingsEntry.search(label, { it }).first().needsAccount)
        }
        assertTrue(!SettingsEntry.search("Новинки исполнителей", { it }).first().needsAccount)
        assertEquals(5, section("Сообщения в Telegram, когда Sonar закрыт"))
        assertEquals(1, section("В сети"))
        assertEquals(1, section("Кто может кинуть трек в очередь"))
    }
}
