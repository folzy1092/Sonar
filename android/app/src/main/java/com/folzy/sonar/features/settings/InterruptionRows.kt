package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.features.player.blend.Choice
import com.folzy.sonar.features.player.blend.ChoiceSheet
import com.folzy.sonar.playback.GaplessPlayback
import com.folzy.sonar.playback.InterruptionMode

@Composable
internal fun InterruptionRows() {
    val prefs = LocalContext.current.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val layer by LocalSettings.values.collectAsState()
    val base = observe(InterruptionMode.KEY) { it.getString(InterruptionMode.KEY, null) }
    val mode = InterruptionMode.read(layer[InterruptionMode.KEY] as? String ?: base)
    val options = listOf(
        Choice("duck", R.drawable.ic_volume, t("Вернуть плавно"), t("Музыка продолжится тихо и за 2 секунды наберёт громкость")),
        Choice("pause", R.drawable.ic_pause, t("Оставить на паузе"), t("Продолжишь сам — кнопкой или с наушников")),
        Choice("none", R.drawable.ic_play, t("Вернуть сразу"), t("Продолжится с той же громкостью")),
    )
    val current = options.first { it.id == mode.raw }
    val title = t("При прерывании")
    var open by remember { mutableStateOf(false) }
    LinkRow(current.icon, title, current.title, { open = true })
    if (open) ChoiceSheet(title, options, mode.raw,
        onPick = {
            prefs.edit().putString(InterruptionMode.KEY, it).apply()
            LocalSettings.drop(InterruptionMode.KEY)
        },
        onDismiss = { open = false },
    )
}

@Composable
internal fun GaplessRow() {
    val prefs = LocalContext.current.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val gapless = mobileFlag(GaplessPlayback.KEY, true)
    ToggleRow(R.drawable.ic_link, t("Бесшовное воспроизведение"),
        t("Следующий трек подгружается заранее и начинается без паузы"), gapless,
        {
            prefs.edit().putBoolean(GaplessPlayback.KEY, it).apply()
            LocalSettings.drop(GaplessPlayback.KEY)
        })
}
