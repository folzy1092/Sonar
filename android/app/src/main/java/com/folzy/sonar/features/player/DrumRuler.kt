package com.folzy.sonar.features.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.SoundMath
import com.folzy.sonar.ui.theme.Theme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// «Барабан» — порт `DrumRuler.swift` (`ios/Sonar/DesignSystem/Components/`, на ПК — `components/Ruler.svelte`): лента
// делений едет под неподвижной меткой по центру. Тянешь вбок — значение меняется шагом `step`, двойной тап — к `reset`.
// Мелкое деление — каждый шаг, среднее — каждые `medium` (на нём вибрация), длинное с подписью — каждые `major`. Пока палец
// на ленте, наружу идёт только `onPreview`, а `onChange` — один раз при отпускании (иначе звук перестраивается на каждый
// кадр); `live` — на каждый шаг, для дешёвого. **Менять в обоих местах: iOS, Android.** Геометрия жеста — `DrumRulerLogic`.

private val SpacingDefault = 7.dp
private val HeightDefault = 56.dp
private val RulerRadius = 14.dp
private val MarkerWidth = 3.dp
private val LongTick = 24.dp
private val MediumTick = 15.dp
private val ShortTick = 8.dp
private val TickLift = 6.dp
private val LabelLift = 8.dp
private const val MARKER_HEIGHT_SHARE = 0.6f
private const val MARKER_LIFT_SHARE = 0.1f
private const val BACKGROUND_ALPHA = 0.6f
private const val SHORT_TICK_ALPHA = 0.7f
private const val FADE_EDGE = 0.18f
private const val LABEL_SP = 11
private const val ACCESSIBILITY_STEP = 1

@Composable
fun DrumRuler(
    value: Double,
    range: ClosedFloatingPointRange<Double>,
    step: Double,
    description: String,
    onChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
    medium: Int = 10,
    major: Int = 100,
    label: (Double) -> String = { "" },
    reset: Double = 0.0,
    spacing: Dp = SpacingDefault,
    height: Dp = HeightDefault,
    live: Boolean = false,
    onPreview: (Double?) -> Unit = {},
) {
    val spacingPx = with(LocalDensity.current) { spacing.toPx() }
    val geometry = remember(range, step, spacingPx, medium) {
        DrumRulerGeometry(range.start, range.endInclusive, step, spacingPx.toDouble(), medium)
    }
    val haptics = LocalHapticFeedback.current
    var session by remember { mutableStateOf<DrumRulerSession?>(null) }
    val latestValue by rememberUpdatedState(value)
    val latestChange by rememberUpdatedState(onChange)
    val latestPreview by rememberUpdatedState(onPreview)
    val shown = session?.current ?: value

    LaunchedEffect(session?.current) { latestPreview(session?.current) }

    // лента едет за значением плавно, а под пальцем — без пружины
    val position by animateFloatAsState(
        targetValue = (shown / step).toFloat(),
        animationSpec = if (session == null) spring() else snap(),
        label = "drum-position",
    )

    fun finish() {
        val done = session ?: return
        val final = geometry.commit(done)
        session = null
        if (final != null && !live) {
            latestChange(final)
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    val shape = RoundedCornerShape(RulerRadius)
    val stateText = label(shown).ifEmpty { shown.toString() }
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(Theme.raised.copy(alpha = BACKGROUND_ALPHA), shape)
            .semantics {
                contentDescription = description
                stateDescription = stateText
                customActions = listOf(
                    CustomAccessibilityAction(t("Больше")) {
                        latestChange(geometry.snapped(latestValue + ACCESSIBILITY_STEP * step * medium))
                        true
                    },
                    CustomAccessibilityAction(t("Меньше")) {
                        latestChange(geometry.snapped(latestValue - ACCESSIBILITY_STEP * step * medium))
                        true
                    },
                )
            }
            .pointerInput(geometry) {
                detectTapGestures(onDoubleTap = {
                    latestChange(reset)
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                })
            }
            .pointerInput(geometry) {
                var translation = 0f
                detectHorizontalDragGestures(
                    onDragStart = { translation = 0f },
                    onDragEnd = { finish() },
                    onDragCancel = { finish() },
                ) { change, amount ->
                    change.consume()
                    translation += amount
                    val moved = geometry.move(session, latestValue, translation.toDouble()) ?: return@detectHorizontalDragGestures
                    session = moved.session
                    if (moved.crossedMedium) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (live && moved.session.current != latestValue) latestChange(moved.session.current)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Tape(
            position = position,
            lower = (range.start / step).roundToInt(),
            upper = (range.endInclusive / step).roundToInt(),
            resetIndex = (reset / step).roundToInt(),
            medium = medium,
            major = major,
            spacingPx = spacingPx,
            step = step,
            label = label,
        )
        val atReset = abs(shown - reset) < step / 2
        Box(
            Modifier
                .offset(y = -height * MARKER_LIFT_SHARE)
                .size(MarkerWidth, height * MARKER_HEIGHT_SHARE)
                .background(if (atReset) Theme.text else Theme.accent, CircleShape),
        )
    }
}

/** Сама лента: деления и подписи; края растворяются. */
@Composable
private fun Tape(
    position: Float,
    lower: Int,
    upper: Int,
    resetIndex: Int,
    medium: Int,
    major: Int,
    spacingPx: Float,
    step: Double,
    label: (Double) -> String,
) {
    val measurer = rememberTextMeasurer()
    val accent = Theme.accent
    val strong = Theme.textSecondary
    val faint = Theme.textTertiary
    Canvas(
        Modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(
                    brush = Brush.horizontalGradient(
                        0f to Color.Transparent,
                        FADE_EDGE to Color.Black,
                        1f - FADE_EDGE to Color.Black,
                        1f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        val center = size.width / 2
        val half = (center / spacingPx).toInt() + 2
        val middle = position.roundToInt()
        for (k in max(lower, middle - half)..min(upper, max(lower, middle + half))) {
            val x = center + (k - position) * spacingPx
            val isMajor = k % major == 0
            val isMedium = k % medium == 0
            val length = (if (isMajor) LongTick else if (isMedium) MediumTick else ShortTick).toPx()
            val color = if (k == resetIndex) accent else if (isMajor || isMedium) strong else faint
            val tickWidth = (if (isMajor) 2.dp else 1.dp).toPx()
            drawRoundRect(
                color = color.copy(alpha = color.alpha * (if (isMedium) 1f else SHORT_TICK_ALPHA)),
                topLeft = Offset(x - tickWidth / 2, size.height / 2 - length / 2 - TickLift.toPx()),
                size = Size(tickWidth, length),
                cornerRadius = CornerRadius(1.dp.toPx()),
            )
            if (isMajor) drawTickLabel(measurer, label(rulerValue(k, step)), x, if (k == resetIndex) accent else faint)
        }
    }
}

private fun DrawScope.drawTickLabel(measurer: TextMeasurer, text: String, x: Float, color: Color) {
    if (text.isEmpty()) return
    val style = TextStyle(
        fontSize = LABEL_SP.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
        color = color,
    )
    val layout = measurer.measure(text, style)
    drawText(layout, topLeft = Offset(x - layout.size.width / 2f, size.height - LabelLift.toPx() - layout.size.height / 2f))
}

/** Значение деления [index]: округлено до тысячных, чтобы дроби не копили ошибку («0.25», а не «0.25000000000000006»). */
private fun rulerValue(index: Int, step: Double): Double = SoundMath.roundHalfAway(index * step * 1000) / 1000
