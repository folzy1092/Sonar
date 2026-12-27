package com.folzy.sonar.features.player

import com.folzy.sonar.playback.fx.EqCurve

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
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
// EqualizerCurveView.swift`): настоящая АЧХ фильтров (`EqualizerLogic.response`), линия 0 дБ и ±6, заливка к нулю, точки
// полос; тянутая полоса подсвечена. **Менять в обоих местах: iOS, Android.**

private val CurveHeight = 120.dp
private val CurveInset = 6.dp
private val DashOn = 3.dp
private val DashOff = 5.dp
private val LineWidth = 2.5.dp
private val DotRadius = 3.dp
private val ActiveDotRadius = 5.5.dp
private const val GRID_DB_STEP = 6.0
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
    Canvas(
        modifier
            .fillMaxWidth()
            .height(CurveHeight)
            .semantics { contentDescription = label }
            .padding(horizontal = CurveInset)
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
    ) {
        val width = size.width
        fun y(db: Double): Float = size.height * (0.5f - (db / (2 * curve.span)).toFloat()) * CURVE_SPAN + size.height * CURVE_TOP
        fun x(part: Double): Float = width * part.toFloat()

        // сетка: 0 дБ сплошной, ±6 пунктиром
        for (db in listOf(-GRID_DB_STEP, 0.0, GRID_DB_STEP)) {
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
