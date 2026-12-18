package com.folzy.sonar.features.player.blend

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.folzy.sonar.core.blend.TransitionMode
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.settings.RowDivider
import com.folzy.sonar.features.settings.Segments
import com.folzy.sonar.features.settings.SettingsSection
import com.folzy.sonar.ui.theme.Sp

// «Переход между треками» в настройках звука — порт `transitionPicker` / `crossfadeSlider` из
// `ios/Sonar/Features/Settings/Player/AudioSettingsView.swift` ↔ ПК `pages/settings/Audio.svelte`: Обычный · Кроссфейд ·
// Сведение поверх `audio.blend` и `audio.crossfade`; длительность кроссфейда 1…12 с; у «Сведения» — своя карточка
// (`BlendSettingsCard`). **Менять во всех местах.** Что пишется при выборе — `BlendScreensLogic.pick`.

@Composable
fun TransitionSection() {
    val (prefs, editor) = rememberBlendPrefs()
    val mode = prefs.mode
    val blendOff = rememberBlendRemoteOff()
    // Sonar Deep: без подписки (и в «Тест Free») «Сведение» не выбрать, сохранённая настройка цела
    val deepUser = rememberBlendDeepUser()
    val locked = BlendDeepLock.locked(deepUser)
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s5)) {
        SettingsSection(
            title = t("Переход между треками"),
            footer = when {
                blendOff -> BlendScreensLogic.remoteOffNote()
                locked -> BlendDeepLock.hint(deepUser)
                else -> transitionFooter(mode)
            },
        ) {
            Segments(
                options = TransitionMode.entries.map { it to BlendScreensLogic.modeTitle(it) },
                selected = mode,
                // отключено дистанционно: «Сведение» не выбрать, сохранённая настройка не меняется
                onSelect = { if (!(blendOff && it == TransitionMode.BLEND)) editor.setMode(it) },
                disabled = if (blendOff || locked) setOf(TransitionMode.BLEND) else emptySet(),
            )
            AnimatedVisibility(visible = mode == TransitionMode.CROSSFADE) {
                Column {
                    RowDivider()
                    val sec = BlendScreensLogic.crossfadeShown(prefs.crossfadeSec)
                    BlendSliderRow(
                        title = t("Длительность"),
                        hint = null,
                        value = sec,
                        range = BlendScreensLogic.MIN_CROSSFADE_SEC..BlendScreensLogic.MAX_CROSSFADE_SEC,
                        shown = BlendScreensLogic.crossfadeLabel(sec),
                        onChange = editor::setCrossfade,
                    )
                }
            }
        }
        if (mode == TransitionMode.BLEND) BlendSettingsCard()
    }
}

private fun transitionFooter(mode: TransitionMode): String {
    val hint = t("Обычный: трек за треком. Кроссфейд: затухание. Сведение: переход по долям, как у диджея")
    if (mode != TransitionMode.BLEND) return hint
    return hint + ". " + t("Сведение слушает доли и тональность треков.")
}
