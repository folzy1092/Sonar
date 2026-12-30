package com.folzy.sonar.features.player

import com.folzy.sonar.playback.fx.EqCurve

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import com.folzy.sonar.ui.theme.TypeScale
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.ui.theme.Theme

// Кривая эквалайзера над полосами — порт `EqualizerCurveView` iPhone (`ios/Sonar/Features/Settings/Player/
// EqualizerCurveView.swift`): настоящая АЧХ фильтров (`EqualizerLogic.response`), линия 0 дБ и текущие пределы шкалы, заливка к нулю, точки
// полос; тянутая полоса подсвечена. **Менять в обоих местах: iOS, Android.**

private val CurveHeight = 96.dp
private val CurveInset = 6.dp
private val DashOn = 3.dp
private val DashOff = 5.dp
private val LineWidth = 2.5.dp
private val DotRadius = 3.dp
private val ActiveDotRadius = 5.5.dp
private const val FILL_TOP_ALPHA = 0.32f
private const val FILL_BOTTOM_ALPHA = 0.04f
private const val SIDE_GRID_ALPHA = 0.5f
private const val DISABLED_ALPHA = 0.4f

// вертикаль: кривая занимает 86% высоты с отступом 7% сверху, как на iPhone
private const val CURVE_SPAN = 0.86f
private const val CURVE_TOP = 0.07f

@Composable
fun EqualizerCurve(gains: List<Double>, active: Int?, enabled: Boolean, modifier: Modifier = Modifier) {
    val curve = remember(gains, enabled) { EqualizerLogic.response(if (enabled) gains else EqMath.flat, null) }
    EqualizerCurve(curve, active, enabled, modifier)
}

@Composable
internal fun EqualizerCurve(curve: EqCurve.Response, active: Int?, enabled: Boolean, modifier: Modifier) {
    val points = curve.points
    val label = t("Суммарная кривая эквалайзера") + ". " + t("Максимальное усиление") + " " +
        t("{gain} дБ", mapOf("gain" to EqualizerLogic.gainLabel(curve.peak)))
    val accent = Theme.accent
    val dot = Theme.text
    val line = Theme.line
    val span = kotlin.math.ceil(curve.span).toInt()
    Column(modifier.fillMaxWidth().semantics { contentDescription = label }.alpha(if (enabled) 1f else DISABLED_ALPHA)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(34.dp).height(CurveHeight)) {
                Text("+$span", Modifier.align(Alignment.TopCenter), style = TypeScale.meta.style(), color = Theme.textSecondary)
                Text("0", Modifier.align(Alignment.Center), style = TypeScale.meta.style(), color = Theme.textSecondary)
                Text("−$span", Modifier.align(Alignment.BottomCenter), style = TypeScale.meta.style(), color = Theme.textSecondary)
            }
            Canvas(Modifier.weight(1f).height(CurveHeight).padding(horizontal = CurveInset)) {
                val width = size.width
                fun y(db: Double): Float = size.height * (0.5f - (db / (2 * span)).toFloat()) * CURVE_SPAN + size.height * CURVE_TOP
                fun x(part: Double): Float = width * part.toFloat()

                // True response uses the scale shown in the axis, not guessed band gains.
                for (db in listOf(-span.toDouble(), 0.0, span.toDouble())) {
                    val zero = db == 0.0
                    drawLine(
                        color = if (zero) line else line.copy(alpha = line.alpha * SIDE_GRID_ALPHA),
                        start = Offset(0f, y(db)),
                        end = Offset(width, y(db)),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = if (zero) null else PathEffect.dashPathEffect(floatArrayOf(DashOn.toPx(), DashOff.toPx())),
                    )
                }
                // заливка под кривой до нуля
                val fill = Path().apply {
                    moveTo(0f, y(0.0))
                    for ((part, db) in points) lineTo(x(part), y(db))
                    lineTo(width, y(0.0))
                    close()
                }
                drawPath(fill, Brush.verticalGradient(listOf(accent.copy(alpha = FILL_TOP_ALPHA), accent.copy(alpha = FILL_BOTTOM_ALPHA))))
                val stroke = Path().apply {
                    points.forEachIndexed { i, (part, db) -> if (i == 0) moveTo(x(part), y(db)) else lineTo(x(part), y(db)) }
                }
                drawPath(stroke, accent, style = Stroke(LineWidth.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                // точки полос
                curve.bands.forEachIndexed { i, point ->
                    if (point == null) return@forEachIndexed
                    val on = active == i
                    drawCircle(
                        color = if (on) accent else dot,
                        radius = (if (on) ActiveDotRadius else DotRadius).toPx(),
                        center = Offset(x(point.first), y(point.second)),
                    )
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 34.dp + CurveInset, end = CurveInset)) {
            val top = minOf(EqCurve.CURVE_MAX_HZ, curve.rate / 2.0 - 1)
            val ticks = listOf(32.0, 125.0, 500.0, 2000.0, 8000.0, 20000.0)
                .filter { it <= top }
            // Keep enough room for every label. At large text or narrow width fall back to fewer ticks.
            val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
            val stride = if (maxWidth.value / (ticks.size.coerceAtLeast(1)) < 36 * fontScale) 2 else 1
            ticks.filterIndexed { index, _ -> index % stride == 0 }.forEach { frequency ->
                val part = EqCurve.position(frequency) / EqCurve.position(top)
                val width = minOf(42.dp, maxWidth)
                Text(EqMath.label(frequency), textAlign = TextAlign.Center, style = TypeScale.meta.style(),
                    color = Theme.textSecondary,
                    modifier = Modifier.offset(x = (maxWidth * part.toFloat() - width / 2f).coerceIn(0.dp, maxWidth - width)).width(width))
            }
        }
    }
}
