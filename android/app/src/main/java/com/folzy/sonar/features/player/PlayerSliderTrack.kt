package com.folzy.sonar.features.player

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.ui.theme.Theme
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Стилизация из SliderStyle.bars. Локальные пики при наличии отображаются отдельно. */
internal fun decorativeBars(seed: String): FloatArray {
    var hash = 1469598103934665603UL
    for (byte in seed.encodeToByteArray()) hash = (hash xor byte.toUByte().toULong()) * 1099511628211UL
    val phase = (hash % 1000UL).toDouble() / 1000 * 6.28
    return FloatArray(48) { i -> (.3 + .7 * abs(sin(i * 1.7 + phase) * cos(i * .31 + phase / 2))).toFloat() }
}

@Composable
internal fun PlayerSliderTrack(
    style: String, fraction: Float, playing: Boolean, seed: String,
    scrubbing: Boolean = false, thickness: Dp = 4.dp,
) {
    val ink = Theme.text
    val dim = ink.copy(alpha = .22f)
    val bars = if (style == "wave_bars") remember(seed) { decorativeBars(seed) } else null
    val path = remember { Path() }
    val animatedFraction = if (style == "smooth" && !scrubbing && rememberPlayerMotionAllowed()) {
        animateFloatAsState(fraction, tween(250, easing = LinearEasing), label = "player-track")
    } else null
    val phase = if (style == "wavy" && playing && rememberPlayerMotionAllowed()) {
        rememberInfiniteTransition(label = "wave").animateFloat(0f, 6.2831855f,
            infiniteRepeatable(tween(1571, easing = LinearEasing)), label = "phase")
    } else null

    Canvas(Modifier.fillMaxWidth().height(if (bars != null) 36.dp else 24.dp)) {
        val width = size.width
        val y = size.height / 2
        val done = width * (animatedFraction?.value ?: fraction).coerceIn(0f, 1f)
        if (bars != null) {
            val step = width / bars.size
            val barWidth = (step - 2.dp.toPx()).coerceAtLeast(step * .45f)
            val height = (if (scrubbing) 34.dp else 28.dp).toPx()
            bars.forEachIndexed { i, scale ->
                val x = step * (i + .5f)
                val half = (height * scale - barWidth).coerceAtLeast(0f) / 2f
                drawLine(if (x <= done) ink else dim, Offset(x, y - half), Offset(x, y + half), barWidth, StrokeCap.Round)
            }
        } else if (style == "wavy") {
            val stroke = (if (scrubbing) 4.dp else 3.dp).toPx()
            drawLine(dim, Offset(done, y), Offset(width, y), stroke, StrokeCap.Round)
            val offset = phase?.value ?: 0f
            path.reset()
            var x = 0f
            while (x <= done) {
                val wave = y + stroke * sin(x / density * .25f - offset)
                if (x == 0f) path.moveTo(x, wave) else path.lineTo(x, wave)
                x += 2.dp.toPx()
            }
            drawPath(path, ink, style = Stroke(width = stroke, cap = StrokeCap.Round))
        } else {
            val stroke = when (style) {
                "thin" -> thickness / 2
                "smooth" -> if (scrubbing) 8.dp else 6.dp
                else -> thickness
            }.toPx()
            drawLine(dim, Offset(0f, y), Offset(width, y), stroke, StrokeCap.Round)
            if (done > 0f) drawLine(ink, Offset(0f, y), Offset(done, y), stroke, StrokeCap.Round)
            if (style == "smooth" || (style == "thin" && scrubbing)) {
                drawCircle(ink, (if (scrubbing && style == "smooth") 10.dp else 7.dp).toPx(), Offset(done, y))
            }
        }
    }
}
