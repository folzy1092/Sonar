package com.folzy.sonar.features.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme

internal data class ArtworkFocusLayout(val side: Dp, val controlsOnRight: Boolean)

/** Вдоль длинной стороны оставляем место для паузы, промежутка и полей у краёв. */
internal fun artworkFocusLayout(width: Dp, height: Dp): ArtworkFocusLayout {
    val room = maxOf(width, height) - Sp.s8 - Sp.s4
    val side = (minOf(minOf(width, height), room) - Sp.s2 * 2).coerceAtLeast(0.dp)
    return ArtworkFocusLayout(side, width > height)
}

@Composable
internal fun PlayerArtworkFocus(
    track: Track,
    playing: Boolean,
    room: RoomControls?,
    onToggle: () -> Unit,
    onReturn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onReturn)
    BoxWithConstraints(
        modifier.fillMaxSize().background(Theme.background)
            .pointerInput(onReturn) { detectTapGestures { onReturn() } }
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.Center,
    ) {
        val layout = artworkFocusLayout(maxWidth, maxHeight)
        val artwork: @Composable () -> Unit = {
            CoverImage(track.coverUrl, layout.side, Sp.s4, Modifier.semantics {
                contentDescription = "${track.title}, ${track.artist}"
            })
        }
        val play: @Composable () -> Unit = { PlayButton(room?.playing ?: playing, Sp.s8, onToggle, room) }
        val exit: @Composable () -> Unit = {
            CircleButton(R.drawable.ic_close, t("Показать управление"), onReturn, size = Ctl.l)
        }
        if (layout.controlsOnRight) {
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.s4), verticalAlignment = Alignment.CenterVertically) {
                artwork()
                Column(verticalArrangement = Arrangement.spacedBy(Sp.s4), horizontalAlignment = Alignment.CenterHorizontally) {
                    exit()
                    play()
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s4), horizontalAlignment = Alignment.CenterHorizontally) {
                artwork()
                Row(horizontalArrangement = Arrangement.spacedBy(Sp.s4), verticalAlignment = Alignment.CenterVertically) {
                    play()
                    exit()
                }
            }
        }
    }
}
