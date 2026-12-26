package com.folzy.sonar.features.player.blend

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.blend.SetEnergy
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlin.math.roundToInt

private val EndInset = 10.dp
private const val STEP = 5

internal enum class EnergyPoint {
    WARMUP, PEAK, FINISH;

    fun value(curve: SetEnergy) = when (this) {
        WARMUP -> curve.warmup
        PEAK -> curve.peak
        FINISH -> curve.finish
    }

    fun withPercent(curve: SetEnergy, percent: Float): SetEnergy {
        if (!percent.isFinite()) return curve
        val value = (percent.coerceIn(0f, 100f) / STEP).roundToInt() * STEP
        return when (this) {
            WARMUP -> curve.copy(warmup = value)
            PEAK -> curve.copy(peak = value)
            FINISH -> curve.copy(finish = value)
        }
    }

    fun at(curve: SetEnergy, y: Float, height: Float, inset: Float) =
        withPercent(curve, 100f * (height - inset - y) / (height - 2 * inset))
}

/** Во время жеста меняется только рисунок. Пересобираем сет один раз, при отпускании точки. */
@Composable
internal fun SetEnergyEditor(value: SetEnergy, onCommit: (SetEnergy) -> Unit) {
    val labels = listOf(t("Разогрев"), t("Пик"), t("Завершение"))
    val points = EnergyPoint.entries
    var preview by remember(value) { mutableStateOf<SetEnergy?>(null) }
    val shown = preview ?: value
    val commit by rememberUpdatedState(onCommit)
    var focused by remember { mutableStateOf<EnergyPoint?>(null) }
    val line = Theme.text
    val guide = Theme.line
    val surface = Theme.surface
    Column(Modifier.background(surface, RoundedCornerShape(Theme.cardRadius)).padding(bottom = Sp.s1)) {
        Box(Modifier.fillMaxWidth().height(64.dp).pointerInput(value) {
            val inset = EndInset.toPx()
            awaitEachGesture {
                val down = awaitFirstDown()
                val bounds = size
                val index = (down.position.x * points.size / bounds.width).toInt().coerceIn(points.indices)
                val point = points[index]
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (bounds != size || event.changes.size != 1) break
                        val change = event.changes.single()
                        if (change.id != down.id || change.isConsumed) break
                        val next = point.at(value, change.position.y, bounds.height.toFloat(), inset)
                        change.consume()
                        if (!change.pressed) {
                            commit(next)
                            break
                        }
                        preview = next
                    }
                } finally {
                    preview = null
                }
            }
        }) {
            Canvas(Modifier.matchParentSize()) {
                val inset = EndInset.toPx()
                val centers = points.map { point ->
                    val x = (point.ordinal + 0.5f) * size.width / points.size
                    val y = inset + (1 - point.value(shown) / 100f) * (size.height - 2 * inset)
                    drawLine(guide, Offset(x, inset), Offset(x, size.height - inset), 1.dp.toPx())
                    Offset(x, y)
                }
                for (i in 1..centers.lastIndex) drawLine(line, centers[i - 1], centers[i], 2.dp.toPx())
                centers.forEachIndexed { i, center ->
                    val radius = if (points[i] == focused) 8.dp else 6.dp
                    drawCircle(surface, radius.toPx(), center)
                    drawCircle(line, radius.toPx(), center, style = Stroke(2.5.dp.toPx()))
                }
            }
            Row(Modifier.matchParentSize()) {
                points.forEachIndexed { i, point ->
                    val percent = point.value(shown)
                    Box(Modifier.weight(1f).fillMaxHeight()
                        .semantics {
                            contentDescription = labels[i]
                            stateDescription = "$percent %"
                            progressBarRangeInfo = ProgressBarRangeInfo(percent.toFloat(), 0f..100f, 100 / STEP - 1)
                            setProgress { requested ->
                                if (!requested.isFinite()) return@setProgress false
                                commit(point.withPercent(value, requested))
                                true
                            }
                        }
                        .onFocusChanged { if (it.isFocused) focused = point else if (focused == point) focused = null }
                        .onPreviewKeyEvent {
                            if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            val delta = when (it.key) {
                                Key.DirectionUp, Key.DirectionRight -> STEP
                                Key.DirectionDown, Key.DirectionLeft -> -STEP
                                else -> return@onPreviewKeyEvent false
                            }
                            commit(point.withPercent(value, (percent + delta).toFloat()))
                            true
                        }
                        .focusable())
                }
            }
        }
        Row(Modifier.fillMaxWidth()) {
            labels.forEach { title ->
                Text(title, Modifier.weight(1f), style = TypeScale.meta.style(),
                    color = Theme.textSecondary, textAlign = TextAlign.Center)
            }
        }
        Row(Modifier.fillMaxWidth()) {
            points.forEach { point ->
                Text("${point.value(shown)} %", Modifier.weight(1f), style = TypeScale.small.style(FontWeight.SemiBold),
                    color = Theme.text, textAlign = TextAlign.Center)
            }
        }
    }
}
