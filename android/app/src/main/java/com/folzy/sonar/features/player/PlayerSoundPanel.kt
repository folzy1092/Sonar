package com.folzy.sonar.features.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.player.blend.BlendSheetContent
import com.folzy.sonar.features.settings.Segments
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.theme.Theme

/** The shared player-sheet surface is tinted by the cover, but text stays on a nearly opaque theme color. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerAudioSheet(onDismiss: () -> Unit, heightFraction: Float = 0.74f, content: @Composable ColumnScope.() -> Unit) {
    // Limit the expanded content as well: don't turn the sheet into a second full-screen player.
    val maxContentHeight = LocalConfiguration.current.screenHeightDp.dp * heightFraction
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background.copy(alpha = 0.96f),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = maxContentHeight), content = content)
    }
}

/** A tab swaps content in-place and never presents the standalone settings sheet. */
@Composable
internal fun PlayerSoundPanel(
    player: PlayerController,
    section: PlayerQuickPanel,
    onSelect: (PlayerQuickPanel) -> Unit,
    onDismiss: () -> Unit,
) {
    PlayerAudioSheet(onDismiss, heightFraction = 0.8f) {
        Segments(
            options = listOf(PlayerQuickPanel.Equalizer to t("Эквалайзер"), PlayerQuickPanel.Blend to t("Переход")),
            selected = section,
            onSelect = onSelect,
            capsule = true,
        )
        // Only the incoming content fades. Disposing EQ immediately releases an audition/preview.
        val motion = rememberPlayerMotionAllowed()
        val enter = remember(section, motion) { Animatable(if (motion) 0.88f else 1f) }
        LaunchedEffect(enter) { if (motion) enter.animateTo(1f, tween(140)) }
        Box(Modifier.fillMaxWidth().weight(1f, fill = false).graphicsLayer { alpha = enter.value }) {
        when (section) {
            PlayerQuickPanel.Equalizer -> EqualizerContent()
            PlayerQuickPanel.Blend -> BlendSheetContent(player)
            PlayerQuickPanel.Closed, PlayerQuickPanel.Speed -> Unit
        }
        }
    }
}
