package com.folzy.sonar.features.shortcuts

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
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
    val target by PlayLinkInbox.pending.collectAsState()
    val gateRequired by SonarApp.account.gateRequired.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(target, gateRequired, flowOpen) {
        val wanted = target ?: return@LaunchedEffect
        if (!PlayLinkGate.canPlay(flowOpen, gateRequired)) return@LaunchedEffect
        PlayLinkInbox.take(wanted)
        // капсула пересчитывается на день, если пора (читает диск и базу) — не на главном потоке
        if (wanted == PlayTarget.Capsule) withContext(Dispatchers.IO) { SonarApp.capsule.refresh() }
        val playback = player.state.value
        val wave = player.waveState.value
        val plan = QuickPlayLogic.plan(
            target = wanted,
            liked = SonarApp.library.liked.value,
            capsule = SonarApp.capsule.tracks.value,
            shuffle = playback.shuffle,
            random = { Random.nextInt(it) },
            waveMix = WaveMix.of(ownWave = wave.active && wave.seed == null, hasCurrent = playback.current != null, isPlaying = playback.isPlaying),
        )
        when (plan) {
            is QuickPlayPlan.Queue -> player.play(plan.tracks, plan.index, t(plan.contextKey))
            QuickPlayPlan.WaveStart -> player.startWave(null)
            QuickPlayPlan.WaveResume -> player.toggle()
            QuickPlayPlan.WaveKeep -> Unit
            is QuickPlayPlan.Empty -> Toast.makeText(context, t(plan.messageKey), Toast.LENGTH_SHORT).show()
        }
    }
}
