package com.folzy.sonar.features.home

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Настроения Sonar Mix — порт `WaveModeSheet` iPhone (`ios/Sonar/Features/Home/WaveModeSheet.swift`). Режимы те же, что на
// ПК (`wave.rs` MODES) и в `WaveMode`. Плитки в две колонки, у каждой свой цвет: подсветка справа и значок; выбранная —
// белая. «Готово» закрывает; если волна играет, она перезапускается в новом настроении (`PlayerController.setWaveMode`).
// Менять в обоих местах: iOS, Android (значки и цвета — `WaveModeStyle`).

private val TileHeight = 58.dp
private val TileRadius = 20.dp
private val TileGap = Sp.s3
private val TilePadding = 18.dp
private val DoneHeight = 56.dp
private const val HUE_GLOW_ALPHA = 0.28f
private const val HUE_START = 0.4f
private const val COLUMNS = 2

/** Значок и цвет настроения: цвета свои у каждого, от обложки не зависят — плитки различаются. */
object WaveModeStyle {
    @DrawableRes
    fun icon(mode: WaveMode, filled: Boolean): Int = if (filled) filledIcon(mode) else outlineIcon(mode)

    @DrawableRes
    private fun outlineIcon(mode: WaveMode): Int = when (mode) {
        WaveMode.Own -> R.drawable.ic_heart
        WaveMode.Fun -> R.drawable.ic_sun
        WaveMode.Calm, WaveMode.Focus -> R.drawable.ic_headphone
        WaveMode.Sad -> R.drawable.ic_rain
        WaveMode.Hard -> R.drawable.ic_bolt
        WaveMode.Night -> R.drawable.ic_moon
        WaveMode.Sleep -> R.drawable.ic_eye_closed
        WaveMode.Popular -> R.drawable.ic_fire
        WaveMode.Fresh -> R.drawable.ic_leaf
    }

    @DrawableRes
    private fun filledIcon(mode: WaveMode): Int = when (mode) {
        WaveMode.Own -> R.drawable.ic_heart_fill
        WaveMode.Fun -> R.drawable.ic_sun_fill
        WaveMode.Calm, WaveMode.Focus -> R.drawable.ic_headphone_fill
        WaveMode.Sad -> R.drawable.ic_rain_fill
        WaveMode.Hard -> R.drawable.ic_bolt_fill
        WaveMode.Night -> R.drawable.ic_moon_fill
        WaveMode.Sleep -> R.drawable.ic_eye_closed_fill
        WaveMode.Popular -> R.drawable.ic_fire_fill
        WaveMode.Fresh -> R.drawable.ic_leaf_fill
    }

    fun hue(mode: WaveMode): Color = when (mode) {
        WaveMode.Own -> Color(0.96f, 0.55f, 0.66f)
        WaveMode.Fun -> Color(0.98f, 0.82f, 0.40f)
        WaveMode.Calm -> Color(0.55f, 0.78f, 0.85f)
        WaveMode.Sad -> Color(0.60f, 0.62f, 0.95f)
        WaveMode.Hard -> Color(0.95f, 0.45f, 0.38f)
        WaveMode.Night -> Color(0.62f, 0.50f, 0.92f)
        WaveMode.Sleep -> Color(0.60f, 0.72f, 0.98f)
        WaveMode.Popular -> Color(0.98f, 0.60f, 0.35f)
        WaveMode.Focus -> Color(0.55f, 0.88f, 0.62f)
        WaveMode.Fresh -> Color(0.62f, 0.90f, 0.48f)
    }
}

/** Лист настроений; [onDismiss] — закрыть (и по «Готово», и по смахиванию). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WaveModeSheet(player: PlayerController, onDismiss: () -> Unit) {
    var picked by remember { mutableStateOf(player.waveMode) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = Theme.background) {
        Column(
            Modifier
                .navigationBarsPadding()
                .padding(horizontal = Sp.gutter)
                .padding(top = Sp.s2, bottom = Sp.s3)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text = t("Настроения"),
                style = TypeScale.body.style(FontWeight.Medium).copy(fontSize = 17.sp),
                color = Theme.textSecondary,
                modifier = Modifier.padding(start = Sp.s1),
            )
            Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(TileGap)) {
                WaveMode.entries.chunked(COLUMNS).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(TileGap)) {
                        row.forEach { mode -> ModeTile(mode, selected = picked == mode, onClick = { picked = mode }, Modifier.weight(1f)) }
                    }
                }
            }
            Text(
                text = t(picked.subtitleKey),
                style = TypeScale.body.style().copy(fontSize = 15.sp),
                color = Theme.textSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
            )
            DoneButton(
                onClick = {
                    if (picked != player.waveMode) player.setWaveMode(picked)
                    onDismiss()
                },
                modifier = Modifier.padding(top = Sp.s5),
            )
        }
    }
}

@Composable
private fun ModeTile(mode: WaveMode, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val hue = WaveModeStyle.hue(mode)
    val haptics = LocalHapticFeedback.current
    val shape = RoundedCornerShape(TileRadius)
    val ink = if (selected) Color.Black else Theme.text
    // подсветка цветом настроения справа, как свет из-за края; выбранная — сплошная белая
    val fill = if (selected) {
        Modifier.background(Color.White, shape)
    } else {
        Modifier
            .background(Theme.raised, shape)
            .background(
                Brush.horizontalGradient(
                    0f to Color.Transparent,
                    HUE_START to Color.Transparent,
                    1f to hue.copy(alpha = HUE_GLOW_ALPHA),
                ),
                shape,
            )
    }
    Row(
        modifier
            .height(TileHeight)
            .pressable(
                scale = 0.96f,
                role = Role.Tab,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
            )
            .semantics { this.selected = selected }
            .then(fill)
            .padding(horizontal = TilePadding),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(WaveModeStyle.icon(mode, filled = selected)),
            contentDescription = null,
            tint = if (selected) Color.Black else hue,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = t(mode.titleKey),
            style = TypeScale.body.style(FontWeight.Medium).copy(fontSize = 18.sp),
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DoneButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(DoneHeight)
            .pressable(scale = 0.97f, onClick = onClick)
            .background(Theme.text, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = t("Готово"),
            style = TypeScale.body.style(FontWeight.SemiBold).copy(fontSize = 19.sp),
            color = Theme.background,
            maxLines = 1,
        )
    }
}
