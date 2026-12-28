package com.folzy.sonar.app.root

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.folzy.sonar.features.settings.PlayerGesture
import kotlin.math.abs

@Composable
internal fun miniGestureModifier(mini: MiniPlayerState, send: ((String) -> Boolean)?): Modifier {
    if (send == null || mini.remoteName != null || mini.roomReturn != null) return Modifier
    val left = PlayerGesture.MiniLeft.selected()
    val right = PlayerGesture.MiniRight.selected()
    val feedback = androidx.compose.ui.platform.LocalHapticFeedback.current
    val dispatch by rememberUpdatedState(send)
    if (left == "off" && right == "off") return Modifier
    return Modifier.pointerInput(mini.trackRef, mini.queuePosition, mini.queueEpoch, mini.timelineEpoch, left, right, feedback) {
        val threshold = 70.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var horizontal = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                val delta = change.position - down.position
                if (!horizontal && delta.getDistance() > viewConfiguration.touchSlop) {
                    if (abs(delta.x) <= abs(delta.y) * 1.2f) break
                    horizontal = true
                }
                if (horizontal) change.consume()
                if (!change.pressed) {
                    if (horizontal && abs(delta.x) >= threshold && abs(delta.x) > abs(delta.y) * 1.2f) {
                        val action = if (delta.x < 0) left else right
                        if (action != "off" && dispatch(action)) feedback.performHapticFeedback(
                            androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                    }
                    break
                }
            }
        }
    }
}
