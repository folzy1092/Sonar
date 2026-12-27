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
        assertEquals(listOf(SettingsEntry.Audio), find("сведЕние"))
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
}
