package com.folzy.sonar.features.player.blend

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendController
import com.folzy.sonar.core.blend.BlendNext
import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.core.blend.BlendView
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.playback.blend.PlainReason
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlin.math.roundToInt

/** Live planner snapshot, never a speculative plan. Actions carry the exact snapshot and queue occurrence. */
@Composable
internal fun NextBlendCard(player: PlayerController, remote: Boolean) {
    val playback by player.state.collectAsState()
    val blend by player.blend.collectAsState()
    val from = playback.current
    val to = playback.upcoming.firstOrNull() ?: playback.nextTrackPreview
    val plan = blend.next?.takeIf {
        it.from == from?.ref && it.to == to?.ref && playback.repeat != RepeatMode.One &&
            blend.phase in listOf(BlendPhase.PLANNED, BlendPhase.PREROLLING, BlendPhase.RUNNING)
    }
    val canAct = plan != null && blend.phase == BlendPhase.PLANNED && playback.isPlaying &&
        !playback.isLoading && !playback.isRecap && !RoomContext.isRoom(playback.context) &&
        playback.lyricsLoop == null && !remote
    BlendCard {
        BlendLabel(t("Следующий переход"))
        if (plan != null && from != null && to != null) {
            val lines = nextBlendLines(plan, from.title, to.title)
            Text(lines.first(), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
            for (line in lines.drop(1)) Text(line, style = TypeScale.small.style(), color = Theme.textSecondary)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                BlendPill(t("Другой момент"), selected = false, enabled = canAct && blend.canChooseMoment,
                    modifier = Modifier.weight(1f)) { player.anotherBlend(playback, plan) }
                BlendPill(t("К переходу"), selected = false, enabled = canAct && blend.canPreview,
                    modifier = Modifier.weight(1f)) { player.previewBlend(playback, plan) }
            }
        } else {
            val analysis = SonarApp.blend
            val tick by analysis.tick.collectAsState()
            val analysisStates = remember(tick, from?.ref, to?.ref) {
                Pair(from?.let { analysis.state(it.ref) }, to?.let { analysis.state(it.ref) })
            }
            val plain = blend.plainReason(from?.ref, to?.ref)
            val message = when {
                remote -> "Играет ПК: переходами управляет он"
                from == null -> "Ничего не играет"
                playback.repeat == RepeatMode.One -> "Повтор трека — сведение не работает"
                to == null -> "Последний трек — перехода не будет"
                plain == PlainReason.Pause -> "Сохраняем паузу в конце трека. Переход без наложения."
                plain == PlainReason.Output -> "Следующий трек не удалось подготовить для сведения. Переход без наложения."
                blend.failed || (playback.durationMs > 0 && playback.durationMs < BlendController.MIN_TRACK_MS) ->
                    "Не удалось подготовить переход"
                analysisStates.first == BlendAnalysisState.FAILED || analysisStates.second == BlendAnalysisState.FAILED ->
                    "Нет анализа для сведения"
                analysisStates.first != BlendAnalysisState.READY || analysisStates.second != BlendAnalysisState.READY ->
                    "Считаю следующий трек…"
                else -> "Подбираю момент…"
            }
            Text(t(message), style = TypeScale.small.style(), color = Theme.textSecondary)
        }
    }
}

internal fun nextBlendLines(next: BlendNext, from: String, to: String): List<String> {
    val plan = next.plan
    fun seconds(ms: Double) = t("{n} с", mapOf("n" to BlendView.fixed(ms / 1000, 1).removeSuffix(".0")))
    return buildList {
        val duration = next.durationMs?.takeIf { it.isFinite() && it >= 0 }?.let(::seconds)
        add(listOfNotNull(
            t(BlendView.kindText(plan.kind).name),
            t(if (plan.sync) "бит в бит" else "Без синхронизации"),
            duration,
            t("момент {rank} из {total}", mapOf("rank" to next.rank.toString(), "total" to next.total.toString())),
        ).joinToString(" · "))
        val start = t("с {time}", mapOf("time" to BlendScreensLogic.time(plan.inMs)))
        add("$from: ${BlendScreensLogic.time(plan.outMs)}–${BlendScreensLogic.time(plan.endAMs)}\n$to: $start")
        next.overlapMs?.takeIf { it.isFinite() && it > 0 }?.let {
            add(t("Звучат вместе") + ": " + seconds(it))
        }
        if (plan.tempoA.isFinite() && plan.tempoA > 0 && plan.tempoB.isFinite() && plan.tempoB > 0) {
            add(t("Темп треков") + ": ${plan.tempoA.roundToInt()} / ${plan.tempoB.roundToInt()} BPM")
        }
    }
}
