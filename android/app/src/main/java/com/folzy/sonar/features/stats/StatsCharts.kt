package com.folzy.sonar.features.stats

import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.min

// Столбики, кольцо по часам и счётчик чисел «Статистики» — порт `Bar`, `HoursRing` (`StatsView.swift`) и `CountUpText`
// (`SystemKit.swift`) iPhone: всё вырастает при появлении каскадом, выбранное — акцентом.

private val MinBar = 4.dp
private val PetalWidth = 4.5.dp
private const val BAR_STAGGER_MS = 18L
private const val BAR_STAGGER_LIMIT = 30
private const val RING_PETALS = 24
private const val RING_INNER = 0.62f
private const val RING_MIN_PETAL = 0.14f
private const val RING_GROW_MS = 900
private const val RING_STAGGER = 0.3f
private const val COUNT_MS = 800
private const val DIM_ALPHA = 0.38f
private const val EMPTY_ALPHA = 0.12f
private const val PETAL_BASE_ALPHA = 0.28f
private const val PETAL_GAIN_ALPHA = 0.4f
private const val PETAL_EMPTY_ALPHA = 0.1f

/** Столбик: растёт снизу при появлении (чем правее, тем позже), [highlighted] — акцентом, пустой — бледный. */
@Composable
fun StatBar(fraction: Float, index: Int, highlighted: Boolean, modifier: Modifier = Modifier) {
    var grown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(min(index, BAR_STAGGER_LIMIT) * BAR_STAGGER_MS)
        grown = true
    }
    val shown by animateFloatAsState(if (grown) fraction.coerceIn(0f, 1f) else 0f, spring(dampingRatio = 0.8f, stiffness = 120f), label = "bar")
    val accent = Theme.accent
    val color by animateColorAsState(
        if (highlighted) accent else accent.copy(alpha = if (fraction > 0f) DIM_ALPHA else EMPTY_ALPHA),
        label = "bar-color",
    )
    BoxWithConstraints(modifier) {
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(maxOf(MinBar, maxHeight * shown))
                .background(color, CircleShape),
        )
    }
}

/** Кольцо из 24 лепестков (час суток): длина — доля от пика, пик — акцентом. Вырастает при появлении. */
@Composable
fun HoursRing(hours: List<Int>, peak: Int?, modifier: Modifier = Modifier) {
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { started = true }
    val grow by animateFloatAsState(if (started) 1f else 0f, tween(RING_GROW_MS, easing = FastOutSlowInEasing), label = "ring")
    val accent = Theme.accent
    val top = max(1, hours.maxOrNull() ?: 1).toFloat()
    Canvas(modifier) {
        val radius = min(size.width, size.height) / 2
        val inner = radius * RING_INNER
        val width = PetalWidth.toPx()
        for (hour in 0 until RING_PETALS) {
            val value = hours.getOrElse(hour) { 0 } / top
            val progress = (grow * (1f + RING_STAGGER) - hour.toFloat() / RING_PETALS * RING_STAGGER).coerceIn(0f, 1f)
            val length = (radius - inner) * (RING_MIN_PETAL + (1f - RING_MIN_PETAL) * value * progress)
            val color = when {
                hour == peak -> accent
                value > 0f -> accent.copy(alpha = PETAL_BASE_ALPHA + PETAL_GAIN_ALPHA * value)
                else -> accent.copy(alpha = PETAL_EMPTY_ALPHA)
            }
            rotate(hour.toFloat() / RING_PETALS * 360f, pivot = center) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(center.x - width / 2, center.y - inner - length),
                    size = Size(width, length),
                    cornerRadius = CornerRadius(width / 2),
                )
            }
        }
    }
}

/** Число, которое при появлении бежит от нуля, а при смене значения — перелистывается. */
@Composable
fun CountUpText(value: Int, size: Float, weight: FontWeight, color: Color, modifier: Modifier = Modifier) {
    val resolver = LocalContext.current.contentResolver
    val animates = remember(resolver) {
        StatsLogic.animatesCounts(Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f))
    }
    var target by remember { mutableIntStateOf(0) }
    LaunchedEffect(value) { target = value }
    val animated by animateIntAsState(target, tween(COUNT_MS, easing = FastOutSlowInEasing), label = "count")
    val shown = if (animates) animated else value
    Text(
        text = shown.toString(),
        style = TextStyle(fontSize = size.sp, fontWeight = weight, fontFeatureSettings = "tnum"),
        color = color,
        maxLines = 1,
        modifier = modifier,
    )
}
