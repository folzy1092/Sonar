package com.folzy.sonar.features.player.blend

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.map
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.blend.BlendPrefs
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.player.PlayerAudioSheet
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Сведение в плеере: выбор характера, оценка и диагностика перехода.

private const val RATE_BUTTON_DP = 40
private const val RATE_ICON_DP = 18
private const val RATE_ALPHA = 0.08f
private const val DISABLED_ALPHA = 0.4f
private const val FLIP = -1f

@Composable
fun BlendSheet(player: PlayerController, onDismiss: () -> Unit) {
    PlayerAudioSheet(onDismiss) {
        BlendSheetContent(player)
    }
}

@Composable
internal fun BlendSheetContent(player: PlayerController) {
    val (prefs, editor) = rememberBlendPrefs()
    val playback by player.state.collectAsState()
    val party by SonarApp.blendParty.title.collectAsState()
    // сет идёт, пока контекст плеера — его название (`BlendPartyStore.isActive`)
    val partyActive = BlendScreensLogic.isOn(false, party, playback.context)
    // замок Sonar Deep: настройка цела, но не звучит — тумблер выглядит выключенным, под ним причина
    val deepUser = rememberBlendDeepUser()
    val locked = BlendDeepLock.locked(deepUser)
    val on = BlendScreensLogic.shownOn(BlendScreensLogic.isOn(prefs.enabled, party, playback.context), locked)
    val rating by player.blendRating.collectAsState()
    // пульт ПК включён: звук и переходы на ПК, команды сведения телефон не выполняет (`PlaybackCommands.postBlend`)
    val remote by remember { RemoteGraph.controller.ui.map { it.isActive } }.collectAsState(false)

    Column(
        Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = Sp.s4, end = Sp.s4, bottom = Sp.s5),
        verticalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        BlendCard {
            BlendToggle(
                title = t("Сведение"),
                subtitle = if (locked) BlendDeepLock.hint(deepUser) else t("Переход по долям, как у диджея, вместо кроссфейда"),
                checked = on,
                onChange = { value ->
                    // замок закрыт — `setEnabled` включить не даст и покажет причину; выключить настройку можно всегда
                    editor.setEnabled(value)
                    if (BlendScreensLogic.endsPartyWhenOff(value, partyActive)) player.endBlendParty()
                },
            )
        }
        if (remote) Text(t("Играет ПК: переходами управляет он"), style = TypeScale.small.style(), color = Theme.textSecondary)
        if (rating.ask != null) RateRow(rating, player, remote)
        OptionsCard(prefs, editor)
        PartyButton(player, partyActive, remote)
    }
}

// MARK: - Оценка прошлого перехода

@Composable
private fun RateRow(view: com.folzy.sonar.core.blend.BlendRatingView, player: PlayerController, remote: Boolean) {
    val row = BlendScreensLogic.rateRow(view) ?: return
    BlendCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(t("Как прошлый переход?"), style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
                Text(row.kindName, style = TypeScale.meta.style(), color = Theme.textSecondary)
            }
            RateButton(score = 1, chosen = row.chosen == 1, answered = row.chosen != null, locked = remote, player = player)
            RateButton(score = -1, chosen = row.chosen == -1, answered = row.chosen != null, locked = remote, player = player)
        }
    }
}

@Composable
private fun RateButton(score: Int, chosen: Boolean, answered: Boolean, locked: Boolean, player: PlayerController) {
    // значка «нравится» нет — тот же палец, перевёрнутый вверх
    Box(
        Modifier
            .size(RATE_BUTTON_DP.dp)
            .alpha(if ((answered && !chosen) || locked) DISABLED_ALPHA else 1f)
            .pressable(scale = 0.88f, enabled = !answered && !locked, onClick = { player.rateBlend(score) })
            .background(Theme.text.copy(alpha = RATE_ALPHA), CircleShape)
            .semantics { contentDescription = BlendScreensLogic.rateDescription(score) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(if (chosen) R.drawable.ic_dislike_fill else R.drawable.ic_dislike),
            contentDescription = null,
            tint = if (chosen) Theme.accent else Theme.text,
            modifier = Modifier.size(RATE_ICON_DP.dp).scale(scaleX = 1f, scaleY = if (score > 0) FLIP else 1f),
        )
    }
}

@Composable
private fun OptionsCard(prefs: BlendPrefsSnapshot, editor: BlendPrefsEditor) {
    val type = prefs.settings.type
    BlendCard {
        BlendLabel(t("Сведение::Вид"))
        BlendChoices(BlendPrefs.types, BlendScreensLogic::kindName, { it == type }) { editor.setType(it.raw) }
        Text(BlendScreensLogic.kindAbout(type), style = TypeScale.small.style(), color = Theme.textSecondary)
    }
}

// MARK: - Сет

@Composable
private fun PartyButton(player: PlayerController, active: Boolean, remote: Boolean) {
    val playback = player.state.collectAsState().value
    if (RoomContext.isRoom(playback.context) || playback.isRecap) return
    val button = BlendScreensLogic.partyButton(active, playback.queue.size, playback.context)
    val enabled = button.enabled && !remote
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .pressable(scale = 0.96f, enabled = enabled, onClick = {
                if (button.active) player.endBlendParty() else player.startBlendParty(playback, button.startName)
            })
            .background(if (button.active) Theme.text else Theme.text.copy(alpha = RATE_ALPHA), CircleShape),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = if (button.active) Theme.accentInk else Theme.text
        Icon(painterResource(R.drawable.ic_crossfade), contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Text(button.title, style = TypeScale.body.style(FontWeight.SemiBold), color = tint)
    }
}

// MARK: - Отладка (Dev)
