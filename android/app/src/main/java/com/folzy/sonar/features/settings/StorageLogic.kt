package com.folzy.sonar.features.settings

import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.ui.format.tracksCount

// Тексты и правила экранов «Хранилище» и «Общие → Сеть» (`StorageSettingsView.swift`, `GeneralSettingsView.swift` iPhone):
// чистые функции, чтобы проверять их без экрана.

object StorageLogic {
    /** Подпись строки «Скачанные треки»: «12 треков, 340 МБ». */
    fun downloadedLine(count: Int, bytes: Long): String {
        // `bytesText` округляет вверх до 1 МБ: пустое хранилище не должно занимать мегабайт
        val size = if (bytes <= 0) t("{n} МБ", mapOf("n" to "0")) else DownloadPlan.bytesText(bytes)
        return "${tracksCount(count)}, $size"
    }

    /** Название сегмента лимита: «5 ГБ». */
    fun limitTitle(gb: Int): String = t("{n} ГБ", mapOf("n" to "$gb"))

    /** Подвал блока «Сеть»: офлайн включён — сколько доступно и сколько запросов не пустили; выключен — ничего. */
    fun offlineFooter(isOn: Boolean, available: Int, blocked: Int): String? {
        if (!isOn) return null
        return "${t("Доступно офлайн")}: $available ${tn(available, "трек", "трека", "треков")} · " +
            t("Запросов заблокировано с включения: {n}", mapOf("n" to "$blocked"))
    }

    /** Что делать с загрузками, когда переключили «Только по Wi‑Fi». */
    enum class WifiOnlyAction { Interrupt, Resume }

    /** Включили при сотовой сети — идущие загрузки обрываются и ждут в очереди Wi‑Fi; иначе очередь продолжается. */
    fun wifiOnlyAction(wifiOnly: Boolean, unmetered: Boolean): WifiOnlyAction =
        if (wifiOnly && !unmetered) WifiOnlyAction.Interrupt else WifiOnlyAction.Resume

    /** Лимит из хранилища → ближайший из сегментов, иначе ни один не подсветится. */
    fun nearestLimit(gb: Int, options: List<Int>): Int = options.minByOrNull { kotlin.math.abs(it - gb) } ?: gb
}
