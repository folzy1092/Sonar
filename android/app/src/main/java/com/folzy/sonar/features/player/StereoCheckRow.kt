package com.folzy.sonar.features.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.fx.StereoCheck
import com.folzy.sonar.playback.fx.StereoSignal
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun StereoCheckRow() {
    val context = LocalContext.current.applicationContext
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val transport by remember {
        PlaybackService.state.map { StereoSignal.busy(it) to it.timelineEpoch }.distinctUntilChanged()
    }.collectAsState(initial = PlaybackService.state.value.let { StereoSignal.busy(it) to it.timelineEpoch })
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    var requested by remember(owner, transport, lifecycle) { mutableStateOf(false) }
    var playback by remember(owner, transport, lifecycle) { mutableStateOf<Job?>(null) }
    var side by remember(owner, transport) { mutableStateOf<StereoSignal.Side?>(null) }
    var result by remember(owner, transport) { mutableStateOf<StereoSignal.Result?>(null) }
    DisposableEffect(lifecycle, owner, transport) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                playback?.cancel()
                requested = false
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    LaunchedEffect(requested, owner, transport, lifecycle) {
        if (!requested || transport.first || lifecycle?.currentState != Lifecycle.State.RESUMED) return@LaunchedEffect
        try {
            playback = currentCoroutineContext().job
            result = StereoCheck.play(context) { side = it }
        } catch (_: TimeoutCancellationException) {
            result = StereoSignal.Result.ERROR
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            result = StereoSignal.Result.ERROR
        } finally {
            playback = null
            requested = false
            side = null
        }
    }
    val hint = when {
        transport.first || result == StereoSignal.Result.BUSY -> t("Приостанови воспроизведение перед проверкой.")
        result == StereoSignal.Result.MUTED -> t("Звук выключен")
        result == StereoSignal.Result.ERROR -> t("Не удалось проверить каналы")
        requested && side == StereoSignal.Side.LEFT -> t("Левый канал")
        requested && side == StereoSignal.Side.RIGHT -> t("Правый канал")
        else -> t("Два тихих сигнала за 2 секунды. Сначала слева, затем справа.")
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter).padding(bottom = Sp.s5),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Column(Modifier.weight(1f)) {
            Text(t("Проверка стереоканалов"), style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
            Text(hint, style = TypeScale.small.style(), color = if (requested) Theme.accent else Theme.textSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        TextButton(enabled = !transport.first, onClick = {
            result = null
            if (requested) {
                requested = false
                playback?.cancel()
            } else requested = lifecycle?.currentState == Lifecycle.State.RESUMED
        }) { Text(if (requested) t("Остановить") else t("Проверить")) }
    }
}
