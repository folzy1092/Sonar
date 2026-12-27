package com.folzy.sonar.features.shortcuts

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.widget.WidgetLaunch
import com.folzy.sonar.features.widget.widgetPlan
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlayerController
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Включает то, что просили ссылкой `sonar://play/…` (кнопка виджета, ярлык значка): ждёт, пока закрыт поток первого запуска
 * ([flowOpen]) и пройдены ворота входа, и играет через общий [player] окна — своих команд плееру тут нет. Ставится в `RootScreen`.
 */
@Composable
fun PlayLinkHost(player: PlayerController, flowOpen: Boolean) {
    val request by PlayLinkInbox.pending.collectAsState()
    val gateRequired by SonarApp.account.gateRequired.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(request, gateRequired, flowOpen) {
        val pending = request ?: return@LaunchedEffect
        if (!PlayLinkGate.canPlay(flowOpen, gateRequired)) return@LaunchedEffect
        val wanted = pending.target
        val owner = SonarApp.account.ownerGeneration.value
        val offline = OfflineFlag.isOn
        val intent = PlaybackCommands.intentGeneration
        val generation = if (pending.widget != null) WidgetLaunch.generation(context) else null
        fun current(): Boolean = generation == null || pending.accepts(generation.value) &&
            intent == PlaybackCommands.intentGeneration && offline == OfflineFlag.isOn
        if (!current()) {
            PlayLinkInbox.take(pending)
            return@LaunchedEffect
        }
        // Не снимаем запрос до завершения чтения. Иначе смена ключа эффекта отменит загрузку.
        if (wanted == PlayTarget.Capsule) withContext(Dispatchers.IO) { SonarApp.capsule.refresh() }
        val playback = player.state.value
        val wave = player.waveState.value
        val mode = WaveMix.of(ownWave = wave.active && wave.seed == null,
            hasCurrent = playback.current != null, isPlaying = playback.isPlaying)
        val plan = if (generation != null) withContext(Dispatchers.IO) {
            widgetPlan(wanted, offline, playback.shuffle, mode, playback.current)
        } else QuickPlayLogic.plan(
            target = wanted,
            liked = SonarApp.library.liked.value,
            capsule = SonarApp.capsule.tracks.value,
            shuffle = playback.shuffle,
            random = { Random.nextInt(it) },
            waveMix = mode,
        )
        if (!PlayLinkInbox.take(pending)) return@LaunchedEffect
        SonarApp.account.withCurrentOwner(owner) {
            if (!current()) return@withCurrentOwner
            when (plan) {
                is QuickPlayPlan.Queue -> player.play(plan.tracks, plan.index, t(plan.contextKey))
                QuickPlayPlan.WaveStart -> player.startWave(null)
                QuickPlayPlan.WaveResume -> {
                    val live = player.state.value
                    if (!live.isPlaying && live.timelineEpoch == playback.timelineEpoch &&
                        live.queueLayoutEpoch == playback.queueLayoutEpoch && live.pos == playback.pos
                    ) player.toggle()
                }
                QuickPlayPlan.WaveKeep -> Unit
                is QuickPlayPlan.Empty -> Toast.makeText(context, t(plan.messageKey), Toast.LENGTH_SHORT).show()
            }
        }
    }
}
