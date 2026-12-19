package com.folzy.sonar.features.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.player.blend.BlendScreensLogic
import com.folzy.sonar.features.player.blend.BlendSheetContent
import com.folzy.sonar.features.settings.Segments
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

/** The shared player-sheet surface is tinted by the cover, but text stays on a nearly opaque theme color. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerAudioSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    // Limit the expanded content as well: don't turn the sheet into a second full-screen player.
    val maxContentHeight = LocalConfiguration.current.screenHeightDp.dp * 0.74f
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
    blendOff: Boolean,
    onSelect: (PlayerQuickPanel) -> Unit,
    onDismiss: () -> Unit,
) {
    PlayerAudioSheet(onDismiss) {
        Segments(
            options = listOf(PlayerQuickPanel.Equalizer to t("Эквалайзер"), PlayerQuickPanel.Blend to t("Сведение")),
            selected = section,
            onSelect = onSelect,
            disabled = if (blendOff) setOf(PlayerQuickPanel.Blend) else emptySet(),
        )
        if (blendOff) {
            Text(
                BlendScreensLogic.remoteOffNote(), style = TypeScale.small.style(),
                color = Theme.textSecondary, modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2),
            )
        }
        when (section) {
            PlayerQuickPanel.Equalizer -> EqualizerContent(embedded = true)
            PlayerQuickPanel.Blend -> BlendSheetContent(player)
            PlayerQuickPanel.Closed, PlayerQuickPanel.Speed -> Unit
        }
    }
}
