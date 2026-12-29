package com.folzy.sonar.features.player.blend

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.core.blend.TransitionMode
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.settings.RowDivider
import com.folzy.sonar.features.settings.ChoiceTiles
import com.folzy.sonar.features.settings.GaplessRow
import com.folzy.sonar.features.settings.SettingsSection
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// «Переход между треками» в настройках звука — порт `transitionPicker` / `crossfadeSlider` из
// `ios/Sonar/Features/Settings/Player/AudioSettingsView.swift` ↔ ПК `pages/settings/Audio.svelte`: Обычный · Кроссфейд ·
// Сведение поверх `audio.blend` и `audio.crossfade`; длительность кроссфейда 1…12 с; у «Сведения» — своя карточка
// (`BlendSettingsCard`). **Менять во всех местах.** Что пишется при выборе — `BlendScreensLogic.pick`.

@Composable
fun TransitionSection(quickPanel: Boolean = false) {
    val (prefs, editor) = rememberBlendPrefs()
    val mode = prefs.mode
    val blendOff = rememberBlendRemoteOff()
    // Sonar Deep: без подписки (и в «Тест Free») «Сведение» не выбрать, сохранённая настройка цела
    val deepUser = rememberBlendDeepUser()
    val locked = BlendDeepLock.locked(deepUser)
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s5)) {
        SettingsSection(
            title = if (quickPanel) null else t("Громкость и переходы"),
            footer = if (quickPanel) null else t("Сведение слушает доли и тональность треков."),
        ) {
            if (!quickPanel) {
                GaplessRow()
                RowDivider()
            }
            Text(t("Переход между треками"), style = TypeScale.body.style(), color = Theme.text,
                modifier = Modifier.padding(horizontal = Sp.s4, vertical = Sp.s2))
            ChoiceTiles(
                options = TransitionMode.entries.map { it.name to BlendScreensLogic.modeTitle(it) },
                selected = mode.name,
                icons = listOf(R.drawable.ic_music, R.drawable.ic_crossfade, R.drawable.ic_disc),
                disabled = BlendScreensLogic.disabledModes(blendOff, locked),
            ) { raw ->
                val picked = TransitionMode.valueOf(raw)
                if (picked.name !in BlendScreensLogic.disabledModes(blendOff, locked)) {
                    editor.setMode(picked)
                    // Как на iPhone: явный выбор режима без сведения завершает сет;
                    // изменение удалённого флага или подписки само по себе этого не делает.
                    if (picked != TransitionMode.BLEND && !RemoteGraph.controller.ui.value.isActive && SonarApp.blendParty.isActive) {
                        PlaybackService.commands.blendEndParty()
                    }
                }
            }
            Text(when {
                blendOff -> BlendScreensLogic.remoteOffNote()
                locked -> BlendDeepLock.hint(deepUser)
                else -> t("Обычный: трек за треком. Кроссфейд: затухание. Сведение: переход по долям, как у диджея")
            }, style = TypeScale.meta.style(), color = Theme.textSecondary,
                modifier = Modifier.padding(horizontal = Sp.s4, vertical = Sp.s2))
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
        if (mode == TransitionMode.BLEND && (!quickPanel || !blendOff && !locked)) BlendSettingsCard()
    }
}
