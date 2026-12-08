package com.folzy.sonar.features.settings

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** Тексты экранов «Хранилище» и «Сеть» — порт `StorageSettingsView` и `GeneralSettingsView` iPhone. */
class StorageLogicTest {
    @Test
    fun `downloaded line counts tracks and size`() {
        assertEquals("0 треков, 0 МБ", StorageLogic.downloadedLine(0, 0))
        assertEquals("2 трека, 3 МБ", StorageLogic.downloadedLine(2, 3L * 1024 * 1024))
        assertEquals("1 трек, 1.5 ГБ", StorageLogic.downloadedLine(1, 3L * 512 * 1024 * 1024))
    }

    @Test
    fun `limit title carries gigabytes`() {
        assertEquals("5 ГБ", StorageLogic.limitTitle(5))
    }

    @Test
    fun `offline footer only when the mode is on`() {
        assertNull(StorageLogic.offlineFooter(isOn = false, available = 4, blocked = 2))
        assertEquals(
            "Доступно офлайн: 1 трек · Запросов заблокировано с включения: 7",
            StorageLogic.offlineFooter(isOn = true, available = 1, blocked = 7),
        )
        assertEquals(
            "Доступно офлайн: 5 треков · Запросов заблокировано с включения: 0",
            StorageLogic.offlineFooter(isOn = true, available = 5, blocked = 0),
        )
    }

    @Test
    fun `nearest limit snaps a stray value onto a segment`() {
        val options = listOf(2, 5, 10, 20, 50)

        assertEquals(5, StorageLogic.nearestLimit(5, options))
        assertEquals(10, StorageLogic.nearestLimit(9, options))
        assertEquals(2, StorageLogic.nearestLimit(0, options))
        assertEquals(50, StorageLogic.nearestLimit(500, options))
        assertEquals(7, StorageLogic.nearestLimit(7, emptyList()))
    }

    @Test
    fun `wifi only on a metered network interrupts running downloads`() {
        assertEquals(StorageLogic.WifiOnlyAction.Interrupt, StorageLogic.wifiOnlyAction(wifiOnly = true, unmetered = false))
    }

    @Test
    fun `wifi only on an unmetered network or turned off resumes the queue`() {
        assertEquals(StorageLogic.WifiOnlyAction.Resume, StorageLogic.wifiOnlyAction(wifiOnly = true, unmetered = true))
        assertEquals(StorageLogic.WifiOnlyAction.Resume, StorageLogic.wifiOnlyAction(wifiOnly = false, unmetered = false))
        assertEquals(StorageLogic.WifiOnlyAction.Resume, StorageLogic.wifiOnlyAction(wifiOnly = false, unmetered = true))
    }
}
