package com.folzy.sonar.features.update

import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.update.ConfirmWindow
import com.folzy.sonar.core.update.InstallStage
import com.folzy.sonar.core.update.UpdateHistoryEntry
import com.folzy.sonar.core.update.UpdateStatus
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class UpdateUiLogicTest {
    @Test
    fun `installed label and percent`() {
        assertEquals("0.1.0 (12)", UpdateUiLogic.installedLabel("0.1.0", 12))
        assertEquals("42%", UpdateUiLogic.percent(0.429f))
        assertEquals("100%", UpdateUiLogic.percent(3f))
        assertEquals("0%", UpdateUiLogic.percent(-1f))
    }

    @Test
    fun `status text covers every state`() {
        assertEquals("Проверяю обновления…", UpdateUiLogic.statusText(null, checking = true))
        assertEquals("Ещё не проверял", UpdateUiLogic.statusText(null, checking = false))
        assertEquals("Актуальная версия", UpdateUiLogic.statusText(UpdateStatus.UpToDate(null), checking = false))
        assertEquals(
            "Не удалось проверить: Объявленных сборок пока нет",
            UpdateUiLogic.statusText(UpdateStatus.Failed("Объявленных сборок пока нет"), checking = false),
        )
        assertEquals(
            "Не удалось проверить: Сервер обновлений ответил 502",
            UpdateUiLogic.statusText(UpdateStatus.Failed("Сервер обновлений ответил {code}", mapOf("code" to "502")), checking = false),
        )
    }

    @Test
    fun `offline mode says the check is off instead of never checked`() {
        assertEquals("Офлайн-режим: проверка выключена", UpdateUiLogic.statusText(null, checking = false, offline = true))
        assertEquals("Офлайн-режим: проверка выключена", UpdateUiLogic.statusText(UpdateStatus.UpToDate(null), checking = false, offline = true))
        assertEquals("Проверяю обновления…", UpdateUiLogic.statusText(null, checking = true, offline = true))
        assertEquals("Ещё не проверял", UpdateUiLogic.statusText(null, checking = false, offline = false))
    }

    @Test
    fun `stage rows`() {
        assertNull(UpdateUiLogic.stageRow(InstallStage.Idle))
        assertEquals("Загрузка обновления · 50%", UpdateUiLogic.stageRow(InstallStage.Downloading(5_242_880, 10_485_760))?.title)
        assertEquals("Загрузка обновления…", UpdateUiLogic.stageRow(InstallStage.Downloading(0, 0))?.title)
        assertEquals("", UpdateUiLogic.stageRow(InstallStage.Downloading(0, 0))?.detail)
        assertEquals("5 МБ из 10 МБ", UpdateUiLogic.stageRow(InstallStage.Downloading(5_242_880, 10_485_760))?.detail)
        assertEquals("Подтверди установку в окне Android", UpdateUiLogic.stageRow(InstallStage.Confirming)?.title)
        assertEquals("Разреши установку из Sonar", UpdateUiLogic.stageRow(InstallStage.NeedsPermission)?.title)
        assertEquals("Установщик ждёт подтверждения", UpdateUiLogic.stageRow(InstallStage.AwaitingUser(ConfirmWindow { }))?.title)
        val failed = UpdateUiLogic.stageRow(InstallStage.Failed("Установка отменена"))
        assertEquals("Не удалось обновить", failed?.title)
        assertEquals("Установка отменена", failed?.detail)
    }

    @Test
    fun `channel tiles go from the widest to the earliest`() {
        assertEquals(listOf("release", "beta", "dev"), UpdateUiLogic.channelTiles(listOf("dev", "beta", "release")))
        assertEquals(listOf("release"), UpdateUiLogic.channelTiles(null))
        assertEquals("Для всех", UpdateUiLogic.channelLook("release").title)
        assertEquals("Бета для тестеров", UpdateUiLogic.channelLook("beta").title)
        assertEquals("Только мне", UpdateUiLogic.channelLook("dev").title)
    }

    @Test
    fun `source line says where each channel takes its builds`() {
        assertEquals("Релиз с сервера Sonar", UpdateUiLogic.sourceLine("release"))
        assertEquals("Бета-сборки владельца, нужен доступ и сервер Sonar", UpdateUiLogic.sourceLine("beta"))
        assertEquals("Сборка, выбранная владельцем на сервере Sonar", UpdateUiLogic.sourceLine("dev"))
    }

    @Test
    fun `card header joins build version and date`() {
        val entry = UpdateHistoryEntry(15, "0.1.1", 1_796_515_200_000L, emptyList(), listOf("x"), emptyList())

        val header = UpdateUiLogic.cardHeader(entry, Lang.En, ZoneOffset.UTC)

        assertEquals("BUILD 15 · 0.1.1 · 6 December 2026", header.replace("СБОРКА", "BUILD"))
        assertTrue(header.startsWith("СБОРКА 15") || header.startsWith("BUILD 15"))
    }

    @Test
    fun `card header without version and date is just the build`() {
        val entry = UpdateHistoryEntry(7, null, null, emptyList(), listOf("x"), emptyList())

        assertEquals("СБОРКА 7", UpdateUiLogic.cardHeader(entry, Lang.Ru, ZoneOffset.UTC))
    }
}
