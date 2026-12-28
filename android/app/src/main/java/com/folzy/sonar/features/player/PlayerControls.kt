package com.folzy.sonar.features.player

import androidx.annotation.DrawableRes
import androidx.compose.foundation.shape.RoundedCornerShape
import com.folzy.sonar.ui.theme.LocalMobileLook
import com.folzy.sonar.ui.theme.MobileLook
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Theme

// Кнопки управления полного плеера — порт `transport` из ios/Sonar/Features/Player/FullPlayerView.swift и
// ControlsLayout.swift, размеры IOS_COMPACT Э5 п.3: без подложки-капсулы, ⤮ 48 · ⏮ 56 · ⏯ 72 (белый круг) · ⏭ 56 · 🔁 48 (Android-цели не меньше 48).
// Менять в обоих местах: размеры и порядок кнопок.

private val SmallSide = 48.dp
private val SmallIcon = 22.dp
private val MidIcon = 34.dp
private val PlayIcon = 32.dp
private val RowHeight = 80.dp
private val PlayInkDark = Color(0xFF111111)
private const val LIGHT_PLATE_ALPHA = 0.08f

/** Transport buttons keep five real 48dp targets whenever the row can fit 240dp.
 * On split-screen/narrow devices shrink the larger layouts first, never their glyphs. */
internal data class TransportButtonSizes(val middle: Float, val play: Float)
internal fun transportButtonSizes(available: Float): TransportButtonSizes {
    val middle = if (available >= 280f) 56f else 48f
    val play = (available - 96f - middle * 2f).coerceIn(48f, 72f)
    return TransportButtonSizes(middle, play)
}

@Composable
internal fun PlayerControls(
    shuffle: Boolean,
    repeat: RepeatMode,
    isPlaying: Boolean,
    onShuffle: () -> Unit,
    onPrevious: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onRepeat: () -> Unit,
    modifier: Modifier = Modifier,
    room: RoomControls? = null,
    onStopLyricsLoop: (() -> Unit)? = null,
) {
    BoxWithConstraints(modifier.fillMaxWidth().height(RowHeight)) {
        val sizes = transportButtonSizes(maxWidth.value)
        val middleSide = sizes.middle.dp
        val playSide = sizes.play.dp
        Row(
            Modifier.fillMaxWidth().height(RowHeight),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ControlButton(
                icon = if (shuffle) R.drawable.ic_shuffle_fill else R.drawable.ic_shuffle,
                side = SmallSide,
                iconSide = SmallIcon,
                tint = if (shuffle) Theme.accent else Theme.textSecondary,
                description = t("Перемешивание"),
                onClick = onShuffle,
                enabled = room == null,
                active = shuffle,
                state = if (shuffle) t("Включено") else t("Выключено"),
            )
            ControlButton(R.drawable.ic_prev_fill, middleSide, MidIcon, Theme.text, t("Предыдущий трек"), onPrevious,
                enabled = room?.canPrevious ?: true)
            PlayButton(room?.playing ?: isPlaying, playSide, onToggle, room)
            ControlButton(R.drawable.ic_next_fill, middleSide, MidIcon, Theme.text, t("Следующий трек"), onNext,
                enabled = room?.canNext ?: true)
            if (onStopLyricsLoop != null) ControlButton(
                icon = R.drawable.ic_repeat_one_fill,
                side = SmallSide,
                iconSide = SmallIcon,
                tint = Theme.accent,
                description = t("Остановить повтор"),
                onClick = onStopLyricsLoop,
                active = true,
                state = t("Повтор фрагмента"),
            ) else ControlButton(
                icon = when (repeat) {
                    RepeatMode.Off -> R.drawable.ic_repeat_all
                    RepeatMode.All -> R.drawable.ic_repeat_all_fill
                    RepeatMode.One -> R.drawable.ic_repeat_one_fill
                },
                side = SmallSide,
                iconSide = SmallIcon,
                tint = if (repeat == RepeatMode.Off) Theme.textSecondary else Theme.accent,
                description = t("Повтор"),
                onClick = onRepeat,
                enabled = room == null,
                active = repeat != RepeatMode.Off,
                state = t(when (repeat) {
                    RepeatMode.Off -> "Повтор: выкл"
                    RepeatMode.All -> "Повтор: всё"
                    RepeatMode.One -> "Повтор: один трек"
                }),
            )
        }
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
    active: Boolean? = null,
    state: String? = null,
    enabled: Boolean = true,
) {
    Box(
        Modifier
            .size(side)
            .clip(CircleShape)
            .alpha(if (enabled) 1f else 0.4f)
            .pressable(scale = 0.88f, enabled = enabled, onClick = onClick)
            .semantics {
                contentDescription = description
                if (active != null) selected = active
                if (state != null) stateDescription = state
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(iconSide))
    }
}

/** ⏯: белый круг 72 с чёрным значком (на светлой теме — серая подложка и тёмный значок), как на iPhone. */
@Composable
private fun PlayButton(isPlaying: Boolean, side: Dp, onClick: () -> Unit, room: RoomControls?) {
    val description = room?.toggleLabel ?: if (isPlaying) t("Пауза") else t("Играть")
    val enabled = room?.canToggle ?: true
    Box(
        Modifier
            .size(side)
            .alpha(if (enabled) 1f else 0.4f)
            .pressable(scale = 0.92f, enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        PlayerPlayGlyph(isPlaying, side, PlayIcon)
    }
}

@Composable
internal fun PlayerPlayGlyph(isPlaying: Boolean, side: Dp, icon: Dp) {
    val light = Theme.tokens.light
    val style = LocalMobileLook.current.text(MobileLook.PLAY)
    val shape = if (style == "square") RoundedCornerShape(side * .25f) else CircleShape
    val fill = when {
        style == "clean" -> Color.Transparent
        light -> Color.Black.copy(alpha = LIGHT_PLATE_ALPHA)
        else -> Color.White
    }
    Box(Modifier.size(side).background(fill, shape), contentAlignment = Alignment.Center) {
        Icon(
            painterResource(if (isPlaying) R.drawable.ic_pause_fill else R.drawable.ic_play_fill),
            contentDescription = null,
            tint = if (light || style == "clean") Theme.text else PlayInkDark,
            modifier = Modifier.size(icon),
        )
    }
}
