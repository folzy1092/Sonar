package com.folzy.sonar.features.player.blend

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import com.folzy.sonar.features.settings.SettingsSection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

@Composable
internal fun BlendDiagnostics() {
    val account by SonarApp.account.state.collectAsState()
    val isDev = remember(account) { SonarDeep.mineReal(SonarApp.account.user).tier == SonarDeep.Tier.Dev }
    if (!isDev) return
    val playback by PlaybackService.state.collectAsState()
    val blend by PlaybackService.blendState.collectAsState()
    val hub = SonarApp.blend
    val tick by hub.tick.collectAsState()
    val stats = remember(tick) { hub.stats() }
    SettingsSection(t("Отладочная панель")) {
        Column(Modifier.padding(Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
            playback.current?.let { track -> DebugRow(t("Отладка::сейчас"), remember(track, tick) { trackLine(track, hub) }) }
            playback.upcoming.firstOrNull()?.let { track -> DebugRow(t("Отладка::следующий"), remember(track, tick) { trackLine(track, hub) }) }
            DebugRow(t("Отладка::переход"), BlendScreensLogic.phaseLine(blend.phase, blend.phaseErrMs))
            DebugRow(t("Отладка::память"), BlendScreensLogic.statsLine(stats.ready, stats.waiting, stats.running, stats.failed, stats.computed))
            blend.next?.let { DebugRow(t("Отладка::план"), BlendScreensLogic.planLine(it)) }
        }
    }
}

/** Строка трека в отладке; перечитывается, когда хаб сообщил об изменении (`tick` — ключ `remember` у вызывающего). */
private fun trackLine(track: Track, hub: com.folzy.sonar.playback.blend.BlendAnalysisHub): String =
    BlendScreensLogic.trackLine(track, hub.peek(track.ref), hub.state(track.ref), hub.failure(track.ref))

@Composable
private fun DebugRow(title: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = TypeScale.meta.style(FontWeight.SemiBold), color = Theme.textSecondary)
        Text(value, style = TypeScale.meta.style(mono = true), color = Theme.text)
    }
}
