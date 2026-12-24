package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.share.LocalSettings

import android.content.SharedPreferences
import com.folzy.sonar.core.blend.BlendKeyNames
import com.folzy.sonar.core.blend.BlendKeys
import com.folzy.sonar.core.blend.BlendPrefs
import com.folzy.sonar.core.blend.BlendSettings

// Настройки второго дека и сведения, как их читает плеер (`SharedPreferences` "settings", docs/SETTINGS.md): сведение
// `audio.blend`, длина кроссфейда `audio.crossfade` (0 — выключен, до 12 с) и `audio.blend_*`. Порт чтения настроек в
// `PlaybackEngine.settings()` (iOS) ↔ `windows/src/player/blend/*`; **менять во всех местах.**
// Читаем на каждом тике (раз в полсекунды): настройку могли поменять на экране в любой момент.

internal class DecksPrefs(private val read: (String) -> Any?) {
    val blendEnabled: Boolean get() = read(BlendKeyNames.ENABLED) == true

    /** Кроссфейд `audio.crossfade`, с: 0 — выключен, иначе 1…[MAX_CROSSFADE_SEC]. */
    val crossfadeSec: Double
        get() = (number(read(BlendKeyNames.CROSSFADE)) ?: 0.0).coerceIn(0.0, MAX_CROSSFADE_SEC)

    fun blendSettings(): BlendSettings = BlendPrefs.blendSettings(
        BlendKeys(
            type = read(BlendKeyNames.TYPE),
            length = read(BlendKeyNames.LENGTH),
            cut = read(BlendKeyNames.CUT),
            tempo = read(BlendKeyNames.TEMPO),
            key = read(BlendKeyNames.KEY),
            timing = read(BlendKeyNames.TIMING),
            startBefore = read(BlendKeyNames.START_BEFORE),
        ),
    )

    private fun number(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.toDoubleOrNull()
        else -> null
    }

    companion object {
        const val MAX_CROSSFADE_SEC = 12.0

        fun of(prefs: SharedPreferences): DecksPrefs = DecksPrefs { key -> LocalSettings[key] ?: prefs.all[key] }
    }
}
