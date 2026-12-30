package com.folzy.sonar.features.player

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.ui.Alignment
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.EqLayerState
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.playback.SoundState
import com.folzy.sonar.playback.fx.EqAudition
import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun EqualizerAudition(prefs: SoundPrefs, sound: SoundState, shown: EqLayerState) {
    val status by remember {
        PlaybackService.state.map { Triple(it.timelineEpoch, it.isPlaying && !it.isLoading && !it.isRecap, it.accountGeneration) }
            .distinctUntilChanged()
    }.collectAsState(Triple(0L, false, 0L))
    val enabled = sound.eqEnabled && !EqMath.isFlat(sound.eqGains)
    val canListen = enabled && status.second && shown.compare == null
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    var session by remember(status, shown, sound.eqHeadroom, sound.eqEnabled) { mutableStateOf<EqAudition?>(null) }
    val active = session
    var ready by remember(active) { mutableStateOf(false) }
    var original by remember(active) { mutableStateOf(false) }
    var noSignal by remember(status, shown) { mutableStateOf(false) }
    DisposableEffect(active, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { active?.ended = true; session = null }
        }
        lifecycle?.addObserver(observer)
        onDispose { active?.ended = true; lifecycle?.removeObserver(observer) }
    }
    LaunchedEffect(active) {
        if (active == null) return@LaunchedEffect
        var elapsed = 0
        while (!active.ended && !active.ready && elapsed < 5000) {
            delay(50)
            elapsed += 50
        }
        if (active.ready) {
            ready = true
            while (!active.ended) delay(100)
        } else if (!active.ended) noSignal = true
        active.ended = true
        session = null
    }
    Column(Modifier.padding(horizontal = Sp.gutter), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        if (shown.compare == null && enabled) {
            if (active == null) {
                if (!canListen || noSignal) Text(t("Для сравнения нужен звук"), style = TypeScale.small.style(), color = Theme.textSecondary)
                Chip(t("Сравнение при равной громкости"), false, canListen, {
                    session = PlaybackCommands.handoffService()?.startEqComparison(status.first, sound.eqGains)
                    noSignal = session == null
                })
            } else {
                Text(if (ready) t("Сравнение при равной громкости") else t("Измеряем громкость…"),
                    style = TypeScale.small.style(), color = Theme.textSecondary)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                    if (ready) {
                        Chip(t("Без эквалайзера"), original, true, { original = true; active.dry = true })
                        Chip(t("С эквалайзером"), !original, true, { original = false; active.dry = false })
                    }
                    Chip(t("Завершить"), false, true, { active.ended = true; session = null })
                }
            }
        }
        if (sound.normalized) {
            Text(t("Включена нормализация громкости"), style = TypeScale.small.style(), color = Theme.textSecondary)
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(t("Компенсация усиления"), style = TypeScale.small.style(), color = Theme.text, modifier = Modifier.weight(1f))
            Switch(
                checked = sound.eqHeadroom,
                onCheckedChange = { prefs.setEqHeadroom(it) },
                enabled = sound.eqEnabled && active == null,
                colors = SwitchDefaults.colors(checkedThumbColor = Theme.accentInk, checkedTrackColor = Theme.accent),
                modifier = Modifier.semantics { contentDescription = t("Компенсация усиления") },
            )
        }
    }
}
