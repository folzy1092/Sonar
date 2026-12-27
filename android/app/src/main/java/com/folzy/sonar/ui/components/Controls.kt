package com.folzy.sonar.ui.components

import com.folzy.sonar.features.player.PlayerSurfaceRole
import com.folzy.sonar.features.player.playerSurface
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Общие кнопки и подписи экранов — порт `Buttons.swift`, `SectionTitle` (`Tokens.swift`) и `HintCard` (`HomeView.swift`)
// iPhone. Нажатие — лёгкое сжатие, как `PressableStyle`; ripple Material не нужен.

private val PressSpring = spring<Float>(dampingRatio = 0.7f, stiffness = 600f)

/** Нажатие с сжатием до [scale] — `PressableStyle` iPhone. Без ripple: вид свой. [onLongClick] — долгое нажатие (меню трека). */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.pressable(
    scale: Float = 0.96f,
    enabled: Boolean = true,
    role: Role? = Role.Button,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val factor by animateFloatAsState(if (pressed) scale else 1f, PressSpring, label = "press")
    Modifier
        .graphicsLayer {
            scaleX = factor
            scaleY = factor
        }
        .combinedClickable(
            interactionSource = source,
            indication = null,
            enabled = enabled,
            role = role,
            onLongClick = onLongClick,
            onClick = onClick,
        )
}

/** Круглая кнопка экранов (назад, очистить, сервис): поверхность 2, как `CircleButton`. */
@Composable
fun CircleButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 52.dp,
    iconSize: Dp = 22.dp,
    enabled: Boolean = true,
    chromeMaterial: Boolean = false,
) {
    Box(
        modifier
            .size(size)
            .pressable(scale = 0.9f, enabled = enabled, onClick = onClick)
            .semantics { this.contentDescription = contentDescription }
            .then(if (chromeMaterial) Modifier.playerSurface(PlayerSurfaceRole.Mini, CircleShape)
                  else Modifier.background(Theme.raised.copy(alpha = SURFACE_ALPHA), CircleShape)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Theme.text, modifier = Modifier.size(iconSize))
    }
}

/** «▶ Слушать» — широкая капсула цвета акцента (`ListenCapsuleButton`). */
@Composable
fun ListenCapsule(
    title: String,
    @DrawableRes icon: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    wrapLabel: Boolean = false,
) {
    Row(
        modifier
            .then(if (wrapLabel) Modifier.heightIn(min = Ctl.l) else Modifier.height(Ctl.l))
            .graphicsLayer { alpha = if (enabled) 1f else DISABLED_ALPHA }
            .pressable(scale = 0.97f, enabled = enabled, onClick = onClick)
            .background(Theme.accent, CircleShape),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Theme.accentInk, modifier = Modifier.size(24.dp))
        Text(
            text = title,
            style = TypeScale.body.style(FontWeight.SemiBold).copy(fontSize = LISTEN_FONT_SP.sp),
            color = Theme.accentInk,
            maxLines = if (wrapLabel) 2 else 1,
            modifier = if (wrapLabel) {
                Modifier.padding(start = 10.dp, end = Sp.s2, top = Sp.s1, bottom = Sp.s1)
            } else Modifier.padding(start = 10.dp),
        )
    }
}

/** Заголовок раздела: `sub`, сверху 24, снизу 8; справа — необязательная подпись-действие. */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = TypeScale.sub.style(),
        color = Theme.text,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.fillMaxWidth().padding(top = Sp.s5, bottom = Sp.s2),
    )
}

/** Подсказка вместо пустого раздела: значок, текст и, если нужно, кнопка-действие. */
@Composable
fun HintCard(
    @DrawableRes icon: Int,
    text: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(HINT_RADIUS)
    Column(
        modifier
            .fillMaxWidth()
            .background(Theme.raised.copy(alpha = HINT_ALPHA), shape)
            .padding(HINT_PADDING),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(painterResource(icon), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(26.dp))
            Text(text = text, style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.weight(1f))
        }
        if (actionLabel != null && onAction != null) {
            Box(
                Modifier
                    .padding(top = Sp.s4)
                    .height(Ctl.m)
                    .pressable(scale = 0.97f, onClick = onAction)
                    .background(Theme.accent, CircleShape)
                    .padding(horizontal = Sp.s5),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = actionLabel,
                    style = TypeScale.body.style(FontWeight.SemiBold),
                    color = Theme.accentInk,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Чип-капсула: выбранный — залит цветом текста, остальные — тонкий контур (чипы «Всё · Треки · …» поиска). */
@Composable
fun ChipPill(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = CircleShape
    Box(
        modifier
            .heightIn(min = Ctl.m)
            .semantics { this.selected = selected }
            .pressable(scale = 0.94f, role = Role.Tab, onClick = onClick)
            .clip(shape)
            .then(
                if (selected) Modifier.background(Theme.text, shape)
                else Modifier.border(CHIP_STROKE, Theme.text.copy(alpha = CHIP_STROKE_ALPHA), shape),
            )
            .padding(horizontal = Sp.s5),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = TypeScale.body.style(FontWeight.Medium),
            color = if (selected) Theme.background else Theme.text,
            maxLines = 1,
        )
    }
}

private const val SURFACE_ALPHA = 0.92f
private const val DISABLED_ALPHA = 0.4f
private const val LISTEN_FONT_SP = 18f
private const val HINT_ALPHA = 0.6f
private val HINT_RADIUS = 22.dp
private val HINT_PADDING = 18.dp
private val CHIP_STROKE = 1.2.dp
private const val CHIP_STROKE_ALPHA = 0.18f
