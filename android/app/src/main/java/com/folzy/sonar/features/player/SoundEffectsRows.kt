package com.folzy.sonar.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.DeepAccess
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.playback.SoundState
import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.playback.fx.HeadphoneCatalog
import com.folzy.sonar.playback.fx.HeadphoneHit
import com.folzy.sonar.playback.fx.SpaceParams
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

@Composable
private fun effectChannels(): Int? = remember {
    PlaybackService.state.map { it.audioSignal?.effectChannels }.distinctUntilChanged()
}.collectAsState(PlaybackService.state.value.audioSignal?.effectChannels).value

@Composable
internal fun SoundEffectsRows() {
    val prefs = SoundPrefs.of(LocalContext.current)
    val sound by prefs.state.collectAsState()
    val state by SonarApp.account.state.collectAsState()
    val owner by FreeTestMode.owner.collectAsState()
    val locked = remember(state, owner) { DeepAccess.locked(SonarDeep.mine((state as? AccountState.SignedIn)?.user)) }
    val active = sound.gated(locked)
    val channels = effectChannels()
    val percent = (active.reverb * 100).roundToInt()
    EffectStep(t("Реверберация"), percent, 100, "%", !locked && channels != 0, 5) { prefs.setReverb(it / 100.0) }
    HorizontalDivider(color = Theme.line)
    EffectStep(t("Пространство"), active.space, if (locked) 2 else SpaceParams.MAX, "D", channels == null || channels == 2,
        1, prefs::setSpace)
    if (locked) Note(t("Реверберация и пространство от 3D доступны с Deep."))
    when (channels) {
        0 -> Note(t("Этот формат не поддерживает обработку звука."))
        1 -> Note(t("Пространство работает только в стерео."))
    }
}

@Composable
private fun EffectStep(label: String, value: Int, max: Int, unit: String, enabled: Boolean, step: Int, update: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = Sp.s2), horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = TypeScale.body.style(FontWeight.Medium),
            color = if (enabled) Theme.text else Theme.textSecondary, modifier = Modifier.weight(1f))
        CircleButton(R.drawable.ic_dash, "$label −", { update((value - step).coerceAtLeast(0)) },
            size = 40.dp, iconSize = 16.dp, enabled = enabled && value > 0)
        Text(if (value == 0) t("Выкл") else "$value$unit", style = TypeScale.small.style(FontWeight.SemiBold, mono = true),
            color = Theme.text, textAlign = TextAlign.Center, modifier = Modifier.widthIn(min = 54.dp))
        CircleButton(R.drawable.ic_plus, "$label +", { update((value + step).coerceAtMost(max)) },
            size = 40.dp, iconSize = 16.dp, enabled = enabled && value < max)
    }
}

@Composable
private fun Note(label: String) {
    Text(label, style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.padding(bottom = Sp.s1))
}

@Composable
internal fun HeadphoneControls(prefs: SoundPrefs, sound: SoundState) {
    val profile = sound.headphones
    val signal by remember {
        PlaybackService.state.map { it.audioSignal }.distinctUntilChanged()
    }.collectAsState(PlaybackService.state.value.audioSignal)
    val supported = signal?.effectChannels != 0
    val unavailable = remember(signal?.sampleRate, profile) {
        val rate = signal?.sampleRate?.toDouble()
        if (rate == null) emptyList() else profile?.filters.orEmpty().filterNot { EqMath.available(it.fc, rate) }
    }
    val usable = supported && (profile == null || unavailable.size < profile.filters.size)
    val offline by OfflineFlag.state.collectAsState()
    var open by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = Sp.gutter), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(profile?.name ?: t("Модель наушников"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
        Note(when {
            !supported -> t("Этот формат не поддерживает обработку звука.")
            profile == null -> t("Коррекция под модель наушников из открытой базы AutoEq. Звучит до твоего эквалайзера")
            !sound.headphoneOn -> t("Выключена: модель помнится, звук ровный")
            else -> t("Коррекция AutoEq · измерения {source}", mapOf("source" to profile.source))
        })
        if (supported && unavailable.isNotEmpty()) {
            Note(t("Недоступные полосы") + " · " + unavailable.joinToString(", ") { EqMath.label(it.fc) })
        }
        if (offline) Note(t("В офлайне база наушников недоступна"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            if (profile != null) Chip(t("Коррекция"), sound.headphoneOn && usable, usable,
                onClick = { prefs.setHeadphoneOn(!sound.headphoneOn) })
            if (!offline && supported) Chip(when {
                open -> t("Закрыть")
                profile == null -> t("Поиск")
                else -> t("Другая модель")
            }, open, true, onClick = { open = !open })
        }
        if (open && !offline && supported) HeadphoneSearch(prefs) { open = false }
    }
}

@Composable
private fun HeadphoneSearch(prefs: SoundPrefs, close: () -> Unit) {
    val app = LocalContext.current.applicationContext as SonarApp
    val catalog = remember(app) { HeadphoneCatalog(app.apiClient) }
    val field = rememberTextFieldState()
    val query = field.text.toString()
    var results by remember(query) { mutableStateOf<List<HeadphoneHit>>(emptyList()) }
    var chosen by remember(query) { mutableStateOf<HeadphoneHit?>(null) }
    var attempt by remember(query) { mutableStateOf(0) }
    var note by remember(query, chosen, attempt) { mutableStateOf<String?>(null) }
    var failed by remember(query, chosen, attempt) { mutableStateOf(false) }
    val key = chosen
    LaunchedEffect(query, key, attempt) {
        if (query.isBlank()) return@LaunchedEffect
        note = t("Загрузка…")
        try {
            if (key == null) {
                delay(350)
                val found = catalog.search(query)
                ensureActive()
                results = found
                note = if (found.isEmpty()) t("Такой модели в AutoEq нет. Попробуй короче, без цвета и года") else null
            } else {
                val model = catalog.load(key)
                ensureActive()
                if (field.text.toString() != query || chosen != key) return@LaunchedEffect
                if (model != null && !OfflineFlag.isOn) {
                    prefs.setHeadphones(model)
                    close()
                } else {
                    failed = true
                    note = t("Коррекция для этой модели не разобралась")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            failed = true
            note = t("Сервер Sonar не отвечает. Попробуй позже")
        }
    }
    BasicTextField(state = field, inputTransformation = InputTransformation.maxLengthTrim(80),
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = TypeScale.body.style().copy(color = Theme.text), cursorBrush = SolidColor(Theme.accent),
        modifier = Modifier.fillMaxWidth().background(Theme.raised, RoundedCornerShape(14.dp)),
        decorator = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = Sp.s3), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) Text(t("Например, «HD 650» или «AirPods Pro»"),
                    style = TypeScale.small.style(), color = Theme.textSecondary)
                inner()
            }
        })
    note?.let { Note(it) }
    if (failed) Chip(t("Ещё раз"), false, true, onClick = { attempt++ })
    for (hit in results) {
        Column(Modifier.fillMaxWidth().pressable(onClick = { chosen = hit }).padding(vertical = Sp.s1)) {
            Text(hit.name, style = TypeScale.body.style(), color = if (key == hit) Theme.accent else Theme.text)
            Note(hit.source)
        }
    }
}
