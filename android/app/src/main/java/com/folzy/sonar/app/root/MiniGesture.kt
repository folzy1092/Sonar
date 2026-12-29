package com.folzy.sonar.app.root

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.folzy.sonar.features.settings.PlayerGesture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Одна страница на каждое вхождение в очередь, даже если ref у соседей совпадает. */
internal data class MiniSwipeSnapshot(
    val current: MiniPlayerState,
    val left: MiniPlayerState?,
    val right: MiniPlayerState?,
) {
    fun neighbor(dx: Float) = if (dx < 0f) left else right
}

/** Сдвиг читается только graphicsLayer, а не RootScreen/BottomChrome на каждом движении. */
internal class MiniSwipeMotion {
    var frame by mutableStateOf<MiniSwipeSnapshot?>(null)
        private set
    var shift by mutableFloatStateOf(0f)
        private set
    private var settling = false
    private var expected: MiniPlayerState? = null
    private var live: MiniPlayerState? = null
    private var job: Job? = null

    fun sync(current: MiniPlayerState) {
        live = current
        val source = frame?.current ?: return
        if (!sameMiniSwipeAnchor(source, current) &&
            (!settling || expected?.let { sameMiniSwipeEntry(it, current) } != true)
        ) reset()
    }

    fun begin(current: MiniPlayerState, left: MiniPlayerState?, right: MiniPlayerState?) {
        reset()
        // Не читать новый прогресс в старой карточке в момент перехода.
        val progress = current.progress()
        frame = MiniSwipeSnapshot(current.copy(progress = { progress }), left, right)
    }

    fun drag(dx: Float, width: Float) {
        val captured = frame ?: return
        shift = miniSwipeOffset(dx, width, captured.neighbor(dx) != null)
    }

    fun reset() {
        job?.cancel(); job = null
        frame = null
        shift = 0f
        settling = false
        expected = null
    }

    fun finish(scope: CoroutineScope, neighbor: MiniPlayerState?, target: Float) {
        if (frame == null) return
        job?.cancel()
        settling = true
        expected = neighbor
        job = scope.launch {
            animate(shift, target, animationSpec = tween(200, easing = LinearOutSlowInEasing)) { value, _ -> shift = value }
            // Команда отправлена при отпускании, а не после анимации. Если сервис ещё не
            // подтвердил позицию, держим только визуальную страницу (до 100 мс).
            if (neighbor != null && live?.let { sameMiniSwipeEntry(neighbor, it) } != true) {
                delay(100)
                if (live?.let { sameMiniSwipeEntry(neighbor, it) } != true) {
                    animate(shift, 0f, animationSpec = tween(200, easing = LinearOutSlowInEasing)) { value, _ -> shift = value }
                }
            }
            job = null
            reset()
        }
    }

    fun cancelled(scope: CoroutineScope) {
        if (!settling && frame != null) finish(scope, null, 0f)
    }
}

@Composable
internal fun miniGestureModifier(
    mini: MiniPlayerState,
    send: ((String) -> Boolean)?,
    neighbor: ((String) -> MiniPlayerState?)?,
    motion: MiniSwipeMotion,
    animate: Boolean,
    width: Float,
    step: Float,
): Modifier {
    val scope = rememberCoroutineScope()
    val left = PlayerGesture.MiniLeft.selected()
    val right = PlayerGesture.MiniRight.selected()
    val feedback = androidx.compose.ui.platform.LocalHapticFeedback.current
    val current by rememberUpdatedState(mini)
    val dispatch by rememberUpdatedState(send)
    val preview by rememberUpdatedState(neighbor)
    val enabled = send != null && mini.remoteName == null && mini.roomReturn == null &&
        (left != "off" || right != "off")
    // Изменение размера/настройки прерывает жест, текущий трек может меняться во время settle.
    LaunchedEffect(width, animate, enabled, left, right) { motion.reset() }
    LaunchedEffect(mini.trackRef, mini.queuePosition, mini.queueEpoch, mini.timelineEpoch) { motion.sync(mini) }
    if (!enabled) return Modifier
    return Modifier.pointerInput(mini.trackRef, mini.queuePosition, mini.queueEpoch, mini.timelineEpoch, left, right, feedback, animate, width) {
        val threshold = 70.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val anchor = current
            var horizontal = false
            var finished = false
            // Область ввода неподвижна в отличие от карточек, иначе delta прыгала бы вместе с пальцем.
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    if (!horizontal && delta.getDistance() > viewConfiguration.touchSlop) {
                        if (!miniSwipeHorizontal(delta.x, delta.y) || !sameMiniSwipeAnchor(anchor, current)) break
                        horizontal = true
                        if (animate) motion.begin(anchor, preview?.invoke(left), preview?.invoke(right))
                    }
                    if (horizontal) {
                        change.consume()
                        if (animate) motion.drag(delta.x, step)
                    }
                    if (!change.pressed) {
                        if (horizontal && sameMiniSwipeAnchor(anchor, current) && miniSwipeAccepted(delta.x, delta.y, threshold)) {
                            val action = if (delta.x < 0) left else right
                            val target = motion.frame?.neighbor(delta.x)
                            val accepted = action != "off" && dispatch?.invoke(action) == true
                            if (accepted) feedback.performHapticFeedback(
                                androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                            if (animate) motion.finish(scope, target.takeIf { accepted },
                                if (accepted && target != null) (if (delta.x < 0f) -step else step) else 0f)
                        } else if (animate) motion.cancelled(scope)
                        finished = true
                        break
                    }
                }
            } finally {
                if (!finished && animate) motion.cancelled(scope)
            }
        }
    }
}
