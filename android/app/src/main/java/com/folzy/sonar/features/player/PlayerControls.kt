package com.folzy.sonar.features.player

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Theme

// Кнопки управления полного плеера — порт `transport` из ios/Sonar/Features/Player/FullPlayerView.swift и
// ControlsLayout.swift, размеры IOS_COMPACT Э5 п.3: без подложки-капсулы, ⤮ 44 · ⏮ 56 · ⏯ 72 (белый круг) · ⏭ 56 · 🔁 44.
// Менять в обоих местах: размеры и порядок кнопок.

private val SmallSide = 44.dp
private val MidSide = 56.dp
private val PlaySide = 72.dp
private val SmallIcon = 22.dp
private val MidIcon = 34.dp
private val PlayIcon = 32.dp
private val RowHeight = 80.dp
private val PlayInkDark = Color(0xFF111111)
private const val LIGHT_PLATE_ALPHA = 0.08f

@Composable
fun PlayerControls(
    shuffle: Boolean,
    repeat: RepeatMode,
    isPlaying: Boolean,
    onShuffle: () -> Unit,
    onPrevious: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onRepeat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().height(RowHeight),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ControlButton(
            icon = R.drawable.ic_shuffle,
            side = SmallSide,
            iconSide = SmallIcon,
            tint = if (shuffle) Theme.accent else Theme.textSecondary,
            description = t("Перемешивание"),
            onClick = onShuffle,
        )
        ControlButton(R.drawable.ic_prev_fill, MidSide, MidIcon, Theme.text, t("Предыдущий трек"), onPrevious)
        PlayButton(isPlaying, onToggle)
        ControlButton(R.drawable.ic_next_fill, MidSide, MidIcon, Theme.text, t("Следующий трек"), onNext)
        ControlButton(
            icon = if (repeat == RepeatMode.One) R.drawable.ic_repeat_one else R.drawable.ic_repeat_all,
            side = SmallSide,
            iconSide = SmallIcon,
            tint = if (repeat == RepeatMode.Off) Theme.textSecondary else Theme.accent,
            description = t("Повтор"),
            onClick = onRepeat,
        )
    }
}

@Composable
private fun ControlButton(
    @DrawableRes icon: Int,
    side: Dp,
    iconSide: Dp,
    tint: Color,
    description: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(side)
            .clip(CircleShape)
            .pressable(scale = 0.88f, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(iconSide))
    }
}

/** ⏯: белый круг 72 с чёрным значком (на светлой теме — серая подложка и тёмный значок), как на iPhone. */
@Composable
private fun PlayButton(isPlaying: Boolean, onClick: () -> Unit) {
    val light = Theme.tokens.light
    val description = if (isPlaying) t("Пауза") else t("Играть")
    Box(
        Modifier
            .size(PlaySide)
            .pressable(scale = 0.92f, onClick = onClick)
            .semantics { contentDescription = description }
            .background(if (light) Color.Black.copy(alpha = LIGHT_PLATE_ALPHA) else Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(if (isPlaying) R.drawable.ic_pause_fill else R.drawable.ic_play_fill),
            contentDescription = null,
            tint = if (light) Theme.text else PlayInkDark,
            modifier = Modifier.size(PlayIcon),
        )
    }
}
