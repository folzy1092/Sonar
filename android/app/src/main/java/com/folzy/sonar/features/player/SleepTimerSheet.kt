package com.folzy.sonar.features.player

import com.folzy.sonar.core.share.LocalSettings

import android.content.Context
import android.content.SharedPreferences
import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.SleepOption
import com.folzy.sonar.playback.SleepPick
import com.folzy.sonar.playback.SleepStore
import com.folzy.sonar.playback.SleepTimer
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Date
import kotlinx.coroutines.delay

// Таймер сна — порт `SleepTimerSection` iPhone (`ios/Sonar/Features/Player/SleepTimerSheet.swift`), как на ПК
// (`player/SleepButton.svelte`): крупно минуты, «Остановится в HH:MM», ползунок 5–180 с шагом 1, пресеты 15 · 30 · 45 · 60 · 90
// (связаны с ползунком), «До конца трека» и «Запустить». Таймер идёт — обратный отсчёт и «Отменить» / «Изменить». Сам
// таймер — в `PlaybackService` (`ServiceSleep`), лист только показывает его и просит. **Менять в обоих местах: iOS, Android.**
// Блок стоит в листе «Звук» (как на iPhone в листе скорости) и отдельным листом из меню играющего трека; оба — только с
// настройкой `player.sleep_button` (`SleepButtonSetting`, выключена по умолчанию).
// Отличия от iPhone: круглых цифр (`.rounded`) нет, вместо haptic `.select` — системный тик ползунка.

private val BigDigitsSp = 48.sp
private val ChipHeight = 36.dp
private val ChipGap = 6.dp
private val WideButtonHeight = 44.dp
private val RunningMoonSide = 34.dp
private val RunningMoonBox = 58.dp
private val HeaderIconSide = 20.dp
private const val CHIP_ALPHA = 0.08f
private const val TRACK_ALPHA = 0.2f
private const val OUTLINE_ALPHA = 0.5f
private const val CLOCK_TICK_MS = 1000L
private const val PREFS = "sonar_player"
private const val KEY_LAST_MINUTES = "sleep.last_minutes"

/** Настройка «Таймер сна в плеере» (`player.sleep_button`, SETTINGS.md): выключена — таймера в меню и листе «Звук» нет. */
object SleepButtonSetting {
    const val KEY = "player.sleep_button"
    private const val SETTINGS_PREFS = "settings"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)

    /** Выключили — запущенный таймер не должен тихо остановить музыку (как на iPhone). */
    fun set(context: Context, on: Boolean) {
        LocalSettings.drop(KEY)
        prefs(context).edit().putBoolean(KEY, on).apply()
        if (!on) PlaybackService.commands.setSleep(null)
    }

    /** Включена ли сейчас; экран перерисовывается сам, когда настройку поменяли. */
    @Composable
    fun rememberIsOn(): Boolean {
        val prefs = prefs(LocalContext.current)
        var on by remember { mutableStateOf(prefs.getBoolean(KEY, false)) }
        DisposableEffect(prefs) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { shared, key ->
                if (key == KEY) on = shared.getBoolean(KEY, false)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val local by LocalSettings.values.collectAsState()
        return local[KEY] as? Boolean ?: on
    }
}

/** Лист «Таймер сна» из меню играющего трека (на iPhone — `.sheet` высотой 390). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SleepTimerSheet(onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        SleepTimerSection(Modifier.navigationBarsPadding().padding(start = Sp.gutter, end = Sp.gutter, bottom = Sp.s5))
    }
}

/** Сам блок: выбор минут, пока таймера нет (или нажали «Изменить»), иначе — обратный отсчёт. */
@Composable
fun SleepTimerSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val timer by SleepStore.state.collectAsState()
    val prefs = remember { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    // с чего ползунок начинает: на что ставили в прошлый раз (у каждого устройства своё)
    var lastMinutes by remember { mutableIntStateOf(SleepPick.clamp(prefs.getInt(KEY_LAST_MINUTES, SleepPick.FALLBACK).toDouble())) }
    var minutes by remember { mutableIntStateOf(lastMinutes) }
    // идущий таймер открыли на «Изменить» — снова ползунок вместо отсчёта
    var editing by remember { mutableStateOf(false) }
    val nowMs = rememberClockMs()
    val running = timer
    val showsEditor = running == null || editing

    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(if (running != null) R.drawable.ic_moon_fill else R.drawable.ic_moon),
                contentDescription = null,
                tint = if (running != null) Theme.accent else Theme.textSecondary,
                modifier = Modifier.size(HeaderIconSide),
            )
            Text(t("Таймер сна"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
        }
        Column(Modifier.fillMaxWidth().padding(top = Sp.s3), horizontalAlignment = Alignment.CenterHorizontally) {
            if (showsEditor) {
                Editor(
                    minutes = minutes,
                    nowMs = nowMs,
                    endOfTrackOn = running?.isEndOfTrack == true,
                    onMinutes = { minutes = it },
                    onEndOfTrack = {
                        PlaybackService.commands.setSleep(SleepOption.EndOfTrack)
                        editing = false
                    },
                    onStart = {
                        lastMinutes = minutes
                        prefs.edit().putInt(KEY_LAST_MINUTES, minutes).apply()
                        PlaybackService.commands.setSleep(SleepOption.Minutes(minutes))
                        editing = false
                    },
                )
            } else if (running != null) {
                Running(
                    timer = running,
                    nowMs = nowMs,
                    onCancel = {
                        PlaybackService.commands.setSleep(null)
                        editing = false
                    },
                    onChange = {
                        val left = running.remainingSeconds(System.currentTimeMillis())
                        minutes = if (left != null) SleepPick.minutesFromLeft(left) else lastMinutes
                        editing = true
                    },
                )
            }
        }
    }
}

/** Часы для подписей: обновляются раз в секунду, пока блок на экране. */
@Composable
private fun rememberClockMs(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(CLOCK_TICK_MS)
        }
    }
    return now
}

@Composable
private fun Editor(
    minutes: Int,
    nowMs: Long,
    endOfTrackOn: Boolean,
    onMinutes: (Int) -> Unit,
    onEndOfTrack: () -> Unit,
    onStart: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    Row(horizontalArrangement = Arrangement.spacedBy(ChipGap), verticalAlignment = Alignment.Bottom) {
        Text(
            text = "$minutes",
            style = TypeScale.display.style(FontWeight.Bold, mono = true).copy(fontSize = BigDigitsSp),
            color = Theme.text,
        )
        Text(t("мин"), style = TypeScale.sub.style(), color = Theme.textSecondary, modifier = Modifier.padding(bottom = Sp.s2))
    }
    StopLine(SleepPick.stopAtMs(nowMs, minutes))
    Slider(
        value = minutes.toFloat(),
        onValueChange = { value ->
            val next = SleepPick.clamp(value.toDouble())
            if (next != minutes) {
                onMinutes(next)
                if (SleepPick.preset(next) != null) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
            }
        },
        valueRange = SleepPick.MIN.toFloat()..SleepPick.MAX.toFloat(),
        steps = SleepPick.MAX - SleepPick.MIN - 1,
        colors = SliderDefaults.colors(
            thumbColor = Theme.text,
            activeTrackColor = Theme.text,
            inactiveTrackColor = Theme.text.copy(alpha = TRACK_ALPHA),
            activeTickColor = Color.Transparent,
            inactiveTickColor = Color.Transparent,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Sp.s3)
            .semantics {
                contentDescription = t("Минуты до паузы")
                stateDescription = t("{n} мин", mapOf("n" to "$minutes"))
            },
    )
    Row(Modifier.fillMaxWidth().padding(top = Sp.s3), horizontalArrangement = Arrangement.spacedBy(ChipGap)) {
        for (preset in SleepPick.PRESETS) {
            PresetChip(preset, on = SleepPick.preset(minutes) == preset, modifier = Modifier.weight(1f)) {
                onMinutes(preset)
                haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = Sp.s4), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        WideButton(t("До конца трека"), primary = false, outlined = endOfTrackOn, modifier = Modifier.weight(1f), onClick = onEndOfTrack)
        WideButton(t("Запустить"), primary = true, modifier = Modifier.weight(1f), onClick = onStart)
    }
}

@Composable
private fun Running(timer: SleepTimer, nowMs: Long, onCancel: () -> Unit, onChange: () -> Unit) {
    if (timer.isEndOfTrack) {
        Box(Modifier.heightIn(min = RunningMoonBox), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_moon_fill), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(RunningMoonSide))
        }
        Text(t("Пауза в конце трека"), style = TypeScale.small.style(), color = Theme.textSecondary)
    } else {
        val left = timer.remainingSeconds(nowMs) ?: 0.0
        Text(
            text = SleepTimer.label(left),
            style = TypeScale.display.style(FontWeight.Bold, mono = true).copy(fontSize = BigDigitsSp),
            color = Theme.text,
            textAlign = TextAlign.Center,
        )
        (timer.mode as? SleepTimer.Mode.Deadline)?.let { StopLine(it.atMs) }
    }
    Row(Modifier.fillMaxWidth().padding(top = Sp.s4), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        WideButton(t("таймер::Отменить"), primary = false, modifier = Modifier.weight(1f), onClick = onCancel)
        WideButton(t("таймер::Изменить"), primary = true, modifier = Modifier.weight(1f), onClick = onChange)
    }
}

/** «Остановится в 08:44» — 12 или 24 часа, как в системе. */
@Composable
private fun StopLine(atMs: Long) {
    val context = LocalContext.current
    val time = DateFormat.getTimeFormat(context).format(Date(atMs))
    Text(
        text = t("Остановится в {time}", mapOf("time" to time)),
        style = TypeScale.small.style(mono = true),
        color = Theme.textSecondary,
    )
}

@Composable
private fun PresetChip(preset: Int, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .heightIn(min = ChipHeight)
            .semantics {
                contentDescription = t("{n} мин", mapOf("n" to "$preset"))
                selected = on
            }
            .pressable(scale = 0.92f, onClick = onClick)
            .background(if (on) Theme.text else Theme.text.copy(alpha = CHIP_ALPHA), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "$preset",
            style = TypeScale.small.style(FontWeight.SemiBold, mono = true),
            color = if (on) Theme.accentInk else Theme.text,
            maxLines = 1,
        )
    }
}

@Composable
private fun WideButton(title: String, primary: Boolean, modifier: Modifier = Modifier, outlined: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier
            .heightIn(min = WideButtonHeight)
            .pressable(scale = 0.95f, onClick = onClick)
            .background(if (primary) Theme.text else Theme.text.copy(alpha = CHIP_ALPHA), CircleShape)
            .border(1.dp, Theme.text.copy(alpha = if (outlined) OUTLINE_ALPHA else 0f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = title,
            style = TypeScale.body.style(FontWeight.SemiBold),
            color = if (primary) Theme.accentInk else Theme.text,
            maxLines = 1,
        )
    }
}
