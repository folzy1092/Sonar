package com.folzy.sonar.features.offline

import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.format.tracksCount

// Тексты и правила интерфейса «Скачать» без Compose. Порт `downloadRow` из `TrackSheet.swift`, `downloadAll` /
// `startDownloads` / подтверждения из `PlaylistScreen.swift` и `StorageSettingsView.swift` (iOS). Правила пачки —
// `DownloadPlan` (ядро). **Менять в обоих местах: iOS и Android.**

/** Строка «Скачать» в меню трека. */
sealed interface DownloadRow {
    /** Локальные файлы скачивать некуда — строки нет. */
    data object Hidden : DownloadRow

    data object Download : DownloadRow

    /** Качается или ждёт очереди: подпись «N %», нажать нельзя. */
    data class Downloading(val percent: Int) : DownloadRow

    data object Remove : DownloadRow
}

object DownloadMenuLogic {
    fun row(track: Track, isDownloaded: Boolean, state: DownloadState?): DownloadRow = when {
        ServiceRegistry.serviceOf(track.ref) == ServiceID.Local -> DownloadRow.Hidden
        state is DownloadState.Downloading -> DownloadRow.Downloading((state.progress * PERCENT).toInt().coerceIn(0, PERCENT))
        state is DownloadState.Queued -> DownloadRow.Downloading(0)
        isDownloaded -> DownloadRow.Remove
        else -> DownloadRow.Download // сорвалась загрузка (Failed) — «Скачать» повторит
    }

    fun percentText(percent: Int): String = "$percent %"

    fun startedToast(track: Track): String = t("Скачиваю «{title}»", mapOf("title" to unwrapQuotes(track.title)))

    /**
     * Название, которое целиком в кавычках («Название», "Name", „Name“), — без крайних: тост ставит свои, иначе выйдет
     * «« Название »». Кавычка только с одной стороны (`"Heroes" (Remastered)`) — часть названия, её не трогаем.
     * **Менять в обоих местах: iOS (`TrackSheet.unwrapQuotes`) и Android.**
     */
    fun unwrapQuotes(title: String): String {
        val trimmed = title.trim()
        if (trimmed.length < 2 || trimmed.first() !in QUOTES || trimmed.last() !in QUOTES) return title
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        if (inner.any { it in QUOTES }) return title
        return inner.ifEmpty { title }
    }

    private const val QUOTES = "«»\"\u201C\u201D\u201E\u201F\u2018\u2019\u201A\u2039\u203A"
    private const val PERCENT = 100
}

/** Что делать по «Скачать всё» (`downloadAll` iOS). */
sealed interface DownloadAllPlan {
    /** Всё уже скачано или стоит в очереди. */
    data object AllDone : DownloadAllPlan

    /** Не хватит места: [summary] — «120 треков · ~1.4 ГБ · свободно 300 МБ». */
    data class NoSpace(val summary: String) : DownloadAllPlan

    /** Много или тяжело — спросить, прежде чем начинать. */
    data class Confirm(val batch: DownloadPlan.Batch) : DownloadAllPlan

    data class Start(val tracks: List<Track>) : DownloadAllPlan
}

object DownloadAllLogic {
    fun plan(
        tracks: List<Track>,
        isDownloaded: (String) -> Boolean,
        isQueued: (String) -> Boolean,
        quality: String,
        free: Long?,
    ): DownloadAllPlan {
        val missing = tracks.filter { !isDownloaded(it.ref) && !isQueued(it.ref) }
        if (missing.isEmpty()) return DownloadAllPlan.AllDone
        val batch = DownloadPlan.Batch(missing, quality, free)
        return when {
            !batch.fits -> DownloadAllPlan.NoSpace(batch.summary)
            batch.needsConfirm -> DownloadAllPlan.Confirm(batch)
            else -> DownloadAllPlan.Start(missing)
        }
    }

    fun toast(plan: DownloadAllPlan): String? = when (plan) {
        DownloadAllPlan.AllDone -> t("Уже скачано")
        is DownloadAllPlan.NoSpace -> t("Не хватит места: {n}", mapOf("n" to plan.summary))
        is DownloadAllPlan.Confirm, is DownloadAllPlan.Start -> null
    }

    fun confirmMessage(batch: DownloadPlan.Batch): String = batch.summary + "\n" + t("Не закрывай Sonar, пока качается")

    fun startedToast(count: Int): String = t("Скачивание: {n}", mapOf("n" to tracksCount(count)))
}

/** Подтверждения удаления скачанного (`confirmClearDownloads` и `StorageSettingsView` iOS). */
object DownloadClearLogic {
    /** «Удалить 12 треков с телефона? Освободится 340 МБ. Загрузки в очереди тоже отменятся.» */
    fun clearMessage(downloadedCount: Int, bytes: Long, hasQueue: Boolean): String =
        t("Удалить {tracks} с телефона? Освободится {size}.", mapOf("tracks" to tracksCount(downloadedCount), "size" to DownloadPlan.bytesText(bytes))) +
            if (hasQueue) " " + t("Загрузки в очереди тоже отменятся.") else ""

    /** «120 треков · ~1.4 ГБ · лимит 5.0 ГБ» — что включение скачает из Любимых. */
    fun likedSummary(batch: DownloadPlan.Batch, limitGB: Int): String =
        listOf(
            tracksCount(batch.tracks.size),
            "~" + DownloadPlan.bytesText(batch.bytes),
            t("лимит {n}", mapOf("n" to DownloadPlan.bytesText(limitGB.toLong() shl GB_SHIFT))),
        ).joinToString(" · ")

    fun likedConfirmMessage(batch: DownloadPlan.Batch, limitGB: Int): String =
        likedSummary(batch, limitGB) + "\n" + t("Не закрывай Sonar, пока качается")

    private const val GB_SHIFT = 30
}
