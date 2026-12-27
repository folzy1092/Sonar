package com.folzy.sonar.features.player

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class CloseDrag(val modifier: Modifier, val offset: () -> Float, val back: () -> Float)

/** Неподвижный прозрачный слой ловит касания, а фон, обложка и контролы съезжают вместе.
 * Под ними остаётся настоящий экран RootScreen со своей навигацией и позицией списка. */
@Composable
internal fun PlayerPullSurface(
    modifier: Modifier,
    pull: CloseDrag,
    backdrop: Modifier,
    gesture: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }.then(gesture)) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            translationY = maxOf(pull.offset(), size.height * pull.back())
        }.then(backdrop)) { content() }
    }
}

/** Локальный плеер с открытым текстом принимает жест только в шапке; пульт — на обложке. */
@Composable
internal fun rememberCloseDrag(zonePx: Float, onClose: () -> Unit): CloseDrag {
    val scope = rememberCoroutineScope()
    val shift = remember { mutableFloatStateOf(0f) }
    val threshold = with(LocalDensity.current) { PlayerClose.CLOSE_DISTANCE_DP.dp.toPx() }
    val currentClose by rememberUpdatedState(onClose)
    val preview = remember { mutableFloatStateOf(0f) }
    var rebound by remember { androidx.compose.runtime.mutableStateOf<Job?>(null) }
    PredictiveBackHandler { events ->
        rebound?.cancel()
        try {
            events.collect { event -> preview.floatValue = event.progress.coerceIn(0f, 1f) }
            currentClose()
        } catch (cancelled: CancellationException) {
            rebound = scope.launch {
                animate(preview.floatValue, 0f, animationSpec = spring(dampingRatio = 1f, stiffness = 340f)) { value, _ ->
                    preview.floatValue = value
                }
            }
            throw cancelled
        }
    }
    val drag = Modifier.pointerInput(zonePx, threshold) {
        var settling: Job? = null
        try {
            awaitEachGesture {
                // Ждём DOWN в Main. Иначе awaitVerticalTouchSlop повторно читает этот же DOWN
                // и видит его потреблённым защитным слоем detectTapGestures в Final.
                val down = awaitFirstDown(requireUnconsumed = false)
                if (down.position.y > zonePx) return@awaitEachGesture
                val slop = awaitVerticalTouchSlopOrCancellation(down.id) { change, over ->
                    if (over > 0f || shift.floatValue > 0f) {
                        settling?.cancel()
                        shift.floatValue = PlayerClose.offsetAfter(shift.floatValue, over)
                        change.consume()
                    }
                } ?: return@awaitEachGesture
                var dx = slop.position.x - down.position.x
                val released = verticalDrag(slop.id) { change ->
                    // После consume() positionChange() равен нулю: всю дельту читаем сначала.
                    val delta = change.positionChange()
                    dx += delta.x
                    shift.floatValue = PlayerClose.offsetAfter(shift.floatValue, delta.y)
                    change.consume()
                }
                if (PlayerClose.shouldClose(shift.floatValue, dx, threshold, released)) {
                    // AnimatedVisibility продолжит закрытие из текущей позиции, не возвращаем плеер наверх.
                    currentClose()
                } else {
                    settling = scope.launch {
                        animate(shift.floatValue, 0f, animationSpec = spring(dampingRatio = 1f, stiffness = 220f)) { value, _ ->
                            shift.floatValue = value
                        }
                    }
                }
            }
        } finally {
            settling?.cancel()
            shift.floatValue = 0f
        }
    }
    return CloseDrag(drag, offset = { shift.floatValue }, back = { preview.floatValue })
}
