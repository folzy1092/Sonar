package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.downloads.DownloadSettings
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.share.LocalSettings

/** Changes affect the next resolved stream, not the player or route already in use. */
@Composable
internal fun QualitySettings() {
    val context = LocalContext.current
    val app = context.applicationContext as SonarApp
    val layer by LocalSettings.values.collectAsState()
    var change by remember { mutableIntStateOf(0) }
    val selected = remember(layer, change) { app.downloadSettings.quality to app.downloadSettings.ytQuality }
    fun set(key: String, raw: String) {
        LocalSettings.drop(key)
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(key, raw).apply()
        app.refreshSourceQuality()
        change++
    }
    SettingsSection(t("Качество звука"), footer = t("Доступное качество зависит от трека и сервиса.")) {
        InfoRow(R.drawable.ic_yandex_music, t("Яндекс Музыка"), t("Битрейт до выбранного значения, кбит/с"))
        Segments(listOf("low" to "192", "medium" to "256", "high" to "320", "lossless" to "FLAC"),
            selected.first, { set(DownloadSettings.QUALITY_KEY, it) })
        RowDivider()
        InfoRow(R.drawable.ic_youtube_music, t("Качество YouTube Music"), null)
        Segments(listOf("normal" to t("Обычное"), "high" to t("Высокое")),
            selected.second, { set(DownloadSettings.YT_QUALITY_KEY, it) })
    }
}
