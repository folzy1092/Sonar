package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.folzy.sonar.core.share.LocalSettings
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.GaplessPlayback
import com.folzy.sonar.playback.InterruptionMode

@Composable
internal fun InterruptionRows() {
    val prefs = LocalContext.current.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val layer by LocalSettings.values.collectAsState()
    val base = observe(InterruptionMode.KEY) { it.getString(InterruptionMode.KEY, null) }
    val mode = InterruptionMode.read(layer[InterruptionMode.KEY] as? String ?: base)
    val gapless = mobileFlag(GaplessPlayback.KEY, true)
    SettingsSection(t("При прерывании")) {
        ChoiceTiles(
            listOf("duck" to "Вернуть плавно", "pause" to "Оставить на паузе", "none" to "Вернуть сразу"),
            mode.raw,
            listOf(R.drawable.ic_volume, R.drawable.ic_pause, R.drawable.ic_play),
            listOf("Музыка продолжится тихо и за 2 секунды наберёт громкость",
                "Продолжишь сам — кнопкой или с наушников", "Продолжится с той же громкостью"),
        ) {
            prefs.edit().putString(InterruptionMode.KEY, it).apply()
            LocalSettings.drop(InterruptionMode.KEY)
        }
        RowDivider()
        ToggleRow(R.drawable.ic_link, t("Бесшовное воспроизведение"),
            t("Следующий трек подгружается заранее и начинается без паузы"), gapless,
            {
                prefs.edit().putBoolean(GaplessPlayback.KEY, it).apply()
                LocalSettings.drop(GaplessPlayback.KEY)
            })
    }
}
