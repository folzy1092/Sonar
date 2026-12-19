package com.folzy.sonar.features.update

import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.update.InstallStage
import com.folzy.sonar.core.update.UpdateChannels
import com.folzy.sonar.core.update.UpdateHistoryEntry
import com.folzy.sonar.core.update.UpdateStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// Тексты экранов «Обновления» и «Обновление» (`UpdatesSettingsView.swift`, `UpdateView.swift` iPhone): чистые функции,
// чтобы проверять их без экрана. Зеркало по смыслу: ios/Sonar/Features/Update/UpdateView.swift — менять в обоих местах.

/** Заголовок и пояснение стадии установки; `null` — установка не идёт. */
data class StageRow(val title: String, val detail: String)

object UpdateUiLogic {
    /** «0.1.0 (12)». */
    fun installedLabel(version: String, build: Int): String = "$version ($build)"

    /** Доля в процентах, вниз: 0…100. */
    fun percent(fraction: Float): String = "${(fraction.coerceIn(0f, 1f) * PERCENT).toInt()}%"

    /** Плитка канала: значок, название и пояснение. */
    data class ChannelLook(val title: String, val subtitle: String)

    fun channelLook(channel: String): ChannelLook = when (channel) {
        "dev" -> ChannelLook(t("Только мне"), t("Сборка, выбранная владельцем на сервере Sonar"))
        "beta" -> ChannelLook(t("Бета для тестеров"), t("Раньше всех, могут быть сырыми"))
        else -> ChannelLook(t("Для всех"), t("Выпущенные сборки"))
    }

    /** Откуда берутся сборки канала — строка под выбором канала (docs/UPDATE_CHANNELS.md). */
    fun sourceLine(channel: String): String = when (channel) {
        "dev" -> t("Сборка, выбранная владельцем на сервере Sonar")
        "beta" -> t("Бета-сборки владельца, нужен доступ и сервер Sonar")
        else -> t("Релиз с сервера Sonar")
    }

    /** Каналы плиток: слева самый открытый («Для всех»), справа самый ранний — как на iPhone. */
    fun channelTiles(allowed: List<String>?): List<String> = UpdateChannels.allowed(allowed).reversed()

    /** «Актуальная версия», «Проверяю…», ошибка — строка статуса под версией; офлайн-режим проверку не делает. */
    fun statusText(status: UpdateStatus?, checking: Boolean, offline: Boolean = false): String {
        if (checking) return t("Проверяю обновления…")
        if (offline && status !is UpdateStatus.Available) return t("Офлайн-режим: проверка выключена")
        return when (status) {
            null -> t("Ещё не проверял")
            is UpdateStatus.UpToDate -> t("Актуальная версия")
            is UpdateStatus.Available -> t("Доступна {label}", mapOf("label" to status.release.label))
            is UpdateStatus.Failed -> if (status.standalone) status.text() else t("Не удалось проверить: {reason}", mapOf("reason" to status.text()))
        }
    }

    /** Стадия установки → строки карточки; `Idle` — без карточки. `NeedsPermission` — карточка с подсказкой про разрешение. */
    fun stageRow(stage: InstallStage): StageRow? = when (stage) {
        InstallStage.Idle -> null
        InstallStage.NeedsPermission -> StageRow(
            t("Разреши установку из Sonar"),
            t("Android спрашивает один раз: включи «Установка неизвестных приложений» для Sonar и вернись сюда."),
        )
        is InstallStage.Downloading -> {
            val title = if (stage.total > 0) {
                t("Загрузка обновления · {percent}", mapOf("percent" to percent(stage.fraction)))
            } else {
                t("Загрузка обновления…")
            }
            val detail = when {
                stage.total > 0 -> t(
                    "{received} из {total}",
                    mapOf("received" to DownloadPlan.bytesText(stage.received), "total" to DownloadPlan.bytesText(stage.total)),
                )
                stage.received > 0 -> DownloadPlan.bytesText(stage.received)
                else -> ""
            }
            StageRow(title, detail)
        }
        InstallStage.Confirming -> StageRow(
            t("Подтверди установку в окне Android"),
            t("Нажми «Установить»: Sonar закроется и откроется уже новой версией. Любимые и настройки сохранятся."),
        )
        is InstallStage.AwaitingUser -> StageRow(
            t("Установщик ждёт подтверждения"),
            t("Android не показал окно, пока Sonar был в фоне. Нажми «Открыть установщик»."),
        )
        is InstallStage.Failed -> StageRow(t("Не удалось обновить"), stage.text())
    }

    /** «СБОРКА 15 · 0.1.1 · 8 декабря 2026» — шапка карточки выпуска. */
    fun cardHeader(entry: UpdateHistoryEntry, lang: Lang, zone: ZoneId = ZoneId.systemDefault()): String {
        val parts = buildList {
            add(t("сборка {n}", mapOf("n" to "${entry.build}")).uppercase(Locale.forLanguageTag(lang.code)))
            entry.version?.let(::add)
            entry.publishedAt?.let { add(dateText(it, lang, zone)) }
        }
        return parts.joinToString(" · ")
    }

    /** «8 декабря 2026» на языке Sonar. */
    fun dateText(millis: Long, lang: Lang, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag(lang.code)).withZone(zone).format(Instant.ofEpochMilli(millis))

    private const val PERCENT = 100
}
