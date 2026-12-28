package com.folzy.sonar.features.player

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.features.settings.ChoiceRow
import com.folzy.sonar.features.settings.RowDivider
import com.folzy.sonar.features.settings.Segments
import com.folzy.sonar.features.settings.SettingsCard
import com.folzy.sonar.features.settings.observe

@Composable
internal fun lyricsAppearance(): LyricsAppearance {
    val layer by LocalSettings.values.collectAsState()
    @Composable fun value(option: LyricsOption): String {
        val base = observe(option.key) { it.getString(option.key, null) }
        return option.read(layer[option.key] ?: base)
    }
    return LyricsAppearance(value(LyricsOption.Mode), value(LyricsOption.Size),
        value(LyricsOption.Style), value(LyricsOption.Animation))
}

@Composable
internal fun LyricsAppearanceRows() {
    val prefs = LocalContext.current.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val current = lyricsAppearance()
    fun apply(option: LyricsOption, value: String) {
        prefs.edit().putString(option.key, value).apply()
        LocalSettings.drop(option.key)
    }
    SettingsCard {
        Segments(LyricsOption.Mode.choices.map { it.first to t(it.second) }, current.mode,
            { apply(LyricsOption.Mode, it) })
        RowDivider()
        ChoiceRow("Размер текста", R.drawable.ic_text_lines, LyricsOption.Size.choices, current.size) {
            apply(LyricsOption.Size, it)
        }
        RowDivider()
        ChoiceRow("Стиль текста", R.drawable.ic_lyrics, LyricsOption.Style.choices, current.style) {
            apply(LyricsOption.Style, it)
        }
        RowDivider()
        ChoiceRow("Анимация", R.drawable.ic_magic, LyricsOption.Animation.choices, current.animation) {
            apply(LyricsOption.Animation, it)
        }
    }
}
