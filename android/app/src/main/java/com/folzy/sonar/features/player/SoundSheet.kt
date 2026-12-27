package com.folzy.sonar.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.SoundMath
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Лист «Звук» — порт `SpeedSheet` iPhone (`ios/Sonar/Features/Player/FullPlayerView.swift`): крупная скорость, пресеты
// 0.75 · 1 · 1.25 · 1.5 · 2, линейка скорости, тон ± (полтона, двойной тап по числу — 0), «Связать тон со скоростью»,
// переход к эквалайзеру. **Менять в обоих местах: iOS, Android** (подписи и пресеты — `SoundSheetLogic`).
// Таймер сна — блок внизу, с настройкой `player.sleep_button` (`SleepTimerSheet.kt`). Не перенесено: «Для этого трека», линейка тона (на Android этого пока нет).

private val RateFontSp = 54.sp
private val PresetHeight = 38.dp
private val StepButtonSide = 36.dp
private val StepIconSide = 16.dp
private val PitchLabelWidth = 66.dp
private val CardRadius = 18.dp
private val RowMinHeight = 56.dp
private const val CHIP_ALPHA = 0.08f
private const val CARD_ALPHA = 0.06f

@Composable
fun SoundSheet(player: PlayerController, onOpenEqualizer: () -> Unit, onDismiss: () -> Unit) {
    val context by remember(player) { player.state.map { it.context }.distinctUntilChanged() }
        .collectAsState(player.state.value.context)
    val controls = roomControls(context)

    PlayerAudioSheet(onDismiss) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = Sp.s4, end = Sp.s4, bottom = Sp.s5),
            verticalArrangement = Arrangement.spacedBy(Sp.s4),
        ) {
            if (controls == null) {
                PersonalTempo(player, onOpenEqualizer)
            } else {
                RoomSpeedControl(controls, SonarApp.rooms)
                Text(t("В комнате личная скорость и тон отключены."), style = TypeScale.small.style(), color = Theme.textSecondary)
                SoundEffectsRows()
                EqualizerRow(onClick = onOpenEqualizer)
            }
            // таймер сна — только с настройкой `player.sleep_button` (выключили — запущенный отменяется)
            if (SleepButtonSetting.rememberIsOn()) SleepTimerSection(Modifier.padding(top = Sp.s1))
        }
    }
}

@Composable
private fun PersonalTempo(player: PlayerController, onOpenEqualizer: () -> Unit) {
    val sound by player.sound.collectAsState()
    val heard by player.heardRate.collectAsState()
    var rateDrag by remember { mutableStateOf<Double?>(null) }
    val shownRate = SoundSheetLogic.shownRate(sound, rateDrag, heard)
    Text(
        text = SoundSheetLogic.rateLabel(shownRate),
        style = TypeScale.display.style(FontWeight.ExtraBold, mono = true).copy(fontSize = RateFontSp),
        color = Theme.text,
        textAlign = TextAlign.Center,
        maxLines = 1,
        modifier = Modifier.fillMaxWidth().padding(top = Sp.s2),
    )
    Presets(selected = SoundSheetLogic.selectedPreset(sound.rate), onPick = player::setRate)
    DrumRuler(
        value = sound.rate,
        range = SoundMath.RATE_MIN..SoundMath.RATE_MAX,
        step = SoundSheetLogic.RATE_STEP,
        description = t("Скорость"),
        medium = SoundSheetLogic.RATE_MEDIUM,
        major = SoundSheetLogic.RATE_MAJOR,
        label = SoundSheetLogic::presetLabel,
        reset = 1.0,
        onPreview = { rateDrag = it },
        onChange = player::setRate,
    )
    Column(Modifier.fillMaxWidth().background(Theme.text.copy(alpha = CARD_ALPHA), RoundedCornerShape(CardRadius)).padding(horizontal = Sp.s3)) {
        PitchRow(
            shownSemitones = SoundSheetLogic.shownSemitones(sound, rateDrag),
            onStep = { player.setPitch(SoundSheetLogic.steppedPitch(sound, it)) },
            onReset = { player.setPitch(0.0) },
        )
        HorizontalDivider(color = Theme.line)
        LinkRow(checked = sound.pitchLinked, onChange = player::setPitchLinked)
        HorizontalDivider(color = Theme.line)
        SoundEffectsRows()
        HorizontalDivider(color = Theme.line)
        EqualizerRow(onClick = onOpenEqualizer)
    }
}

@Composable
private fun Presets(selected: Double?, onPick: (Double) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        for (preset in SoundSheetLogic.PRESETS) {
            val on = preset == selected
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = PresetHeight)
                    .pressable(scale = 0.92f, onClick = { onPick(preset) })
                    .background(if (on) Theme.text else Theme.text.copy(alpha = CHIP_ALPHA), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = SoundSheetLogic.presetLabel(preset),
                    style = TypeScale.small.style(FontWeight.SemiBold),
                    color = if (on) Theme.accentInk else Theme.text,
                    maxLines = 1,
                )
            }
        }
    }
}

/** «Тон»: − · число · +; двойной тап по числу — 0. */
@Composable
private fun PitchRow(shownSemitones: Double, onStep: (Int) -> Unit, onReset: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(t("Тон"), style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, modifier = Modifier.weight(1f))
        CircleButton(R.drawable.ic_dash, t("Тон ниже"), { onStep(-1) }, size = StepButtonSide, iconSize = StepIconSide)
        Text(
            text = SoundSheetLogic.pitchLabel(shownSemitones),
            style = TypeScale.body.style(FontWeight.SemiBold, mono = true),
            color = Theme.text,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier
                .widthIn(min = PitchLabelWidth)
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onReset() }) },
        )
        CircleButton(R.drawable.ic_plus, t("Тон выше"), { onStep(1) }, size = StepButtonSide, iconSize = StepIconSide)
    }
}

@Composable
private fun LinkRow(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = RowMinHeight).padding(vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(t("Связать тон со скоростью"), style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
            Text(t("Slowed / sped up: скорость меняет высоту звука"), style = TypeScale.meta.style(), color = Theme.textSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Theme.accentInk,
                checkedTrackColor = Theme.accent,
                checkedBorderColor = Theme.accent,
                uncheckedThumbColor = Theme.textSecondary,
                uncheckedTrackColor = Theme.raisedHigh,
                uncheckedBorderColor = Theme.raisedHigh,
            ),
        )
    }
}

@Composable
private fun EqualizerRow(onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = RowMinHeight).pressable(scale = 0.99f, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(t("Эквалайзер"), style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, modifier = Modifier.weight(1f))
        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(22.dp))
    }
}
