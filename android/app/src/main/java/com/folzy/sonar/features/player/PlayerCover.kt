package com.folzy.sonar.features.player

import com.folzy.sonar.features.settings.ChromeOption
import com.folzy.sonar.features.settings.PlayerGesture
import kotlinx.coroutines.coroutineScope

import com.folzy.sonar.ui.components.CoverPoint
import com.folzy.sonar.ui.components.LocalCoverMotion
import com.folzy.sonar.ui.components.coverEnd
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.components.CoverImage
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Обложка полного плеера и свайп по ней — порт `coverArea` / `coverReleased` из ios/Sonar/Features/Player/FullPlayerView.swift
// и `CoverSwipe` (PlayerCompact.swift), IOS_COMPACT Э5 п.6–7: обложка идёт за пальцем 1:1; отпустил дальше трети ширины
// или быстро — сразу следующий / предыдущий трек, новая обложка встаёт на место без сдвига; не дотянул — пружина назад
// (единственная анимация здесь). Смена трека без анимации. Соседних обложек с краю (карусель iPhone, COMMUNITY Э9) нет.
// Менять в обоих местах: порог свайпа и размеры обложки.

private val SideMargin = 22.dp
private val VerticalMargin = 18.dp
private val CoverRadius = 16.dp
private val ShadowElevation = 24.dp
private const val SHADOW_ALPHA = 0.45f

/** Пружина возврата обложки (как у мини-плеера: `Motion.spring` iPhone). */
private const val SPRING_DAMPING = 0.84f
private const val SPRING_STIFFNESS = 220f

/** Сколько ждём, пока плеер сменит трек после засчитанного свайпа; не сменил (тот же трек в очереди) — обложка возвращается. */
private const val CHANGE_WAIT_MS = 300L

/**
 * @param ref ссылка играющего трека: сменилась — обложка тут же встаёт на место.
 * @param canGo есть ли трек в эту сторону; нет — обложка тянется с сопротивлением и возвращается.
 * @param onSwipe свайп засчитан.
 * @param onToggle тот же транспорт, что у кнопки Play/Pause, с ref/epoch чистого UP для проверки в сервисе.
 * @param showCard рисовать ли карточку-обложку. Вид «Большой»: нет — обложка уже на весь экран (`PlayerLargeBackdrop`), а здесь
 * остаётся прозрачная область под тап и свайп соседних треков.
 */
@Composable
fun PlayerCover(
    ref: String?,
    coverUrl: String?,
    canGo: (SwipeDirection) -> Boolean,
    onSwipe: (SwipeDirection) -> Unit,
    playbackEpoch: Long,
    playing: Boolean,
    onToggle: (ref: String, epoch: Long) -> Unit,
    isCurrent: () -> Boolean,
    modifier: Modifier = Modifier,
    showCard: Boolean = true,
    queueEpoch: Long = 0,
    onGesture: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val currentCanGo by rememberUpdatedState(canGo)
    val currentOnSwipe by rememberUpdatedState(onSwipe)
    val currentRef by rememberUpdatedState(ref)
    val currentEpoch by rememberUpdatedState(playbackEpoch)
    val currentToggle by rememberUpdatedState(onToggle)
    val currentIsCurrent by rememberUpdatedState(isCurrent)
    val tapEnabled = ChromeOption.CoverTap.observe()
    val doubleTap = PlayerGesture.DoubleTap.selected()
    val tripleTap = PlayerGesture.TripleTap.selected()
    val currentAction by rememberUpdatedState(onGesture)
    val coverLabel = t("Обложка")
    val toggleLabel = if (playing) t("Пауза") else t("Играть")
    var shiftPx by remember { mutableFloatStateOf(0f) }
    // сдвиг принадлежит треку, на котором его начали: трек сменился — сдвиг не показываем уже в этом кадре
    var shiftRef by remember { mutableStateOf<String?>(null) }
    var settle by remember { mutableStateOf<Job?>(null) }
    val haptics = LocalHapticFeedback.current

    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val side: Dp = minOf(maxWidth - SideMargin * 2, maxHeight - VerticalMargin * 2).coerceAtLeast(0.dp)
        val widthPx = with(LocalDensity.current) { side.toPx() }

        LaunchedEffect(ref, playbackEpoch, queueEpoch, widthPx) {
            settle?.cancel()
            shiftPx = 0f
        }

        fun springBack(velocity: Float) {
            settle?.cancel()
            settle = scope.launch {
                animate(
                    initialValue = shiftPx,
                    targetValue = 0f,
                    initialVelocity = velocity,
                    animationSpec = spring(dampingRatio = SPRING_DAMPING, stiffness = SPRING_STIFFNESS),
                ) { value, _ -> shiftPx = value }
            }
        }

        val radius = playerCoverRadius(side, CoverRadius)
        val shape = RoundedCornerShape(radius)
        Box(
            (if (showCard) Modifier.size(side) else Modifier.fillMaxSize())
                .pointerInput(ref, playbackEpoch, queueEpoch, widthPx) {
                    if (ref == null || widthPx <= 0f) return@pointerInput
                    // У draggable отмена и отпускание без скорости ведут в один onDragStopped.
                    // Здесь переключаемся лишь по чистому UP того же указателя и той же строки.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val velocity = VelocityTracker()
                        velocity.addPosition(down.uptimeMillis, down.position)
                        var total = 0f
                        fun move(delta: Float) {
                            total += delta
                            val direction = if (total < 0) SwipeDirection.Left else SwipeDirection.Right
                            shiftRef = ref
                            shiftPx = CoverSwipe.offset(total, widthPx, currentCanGo(direction))
                        }
                        var claimed = false
                        var released = false
                        val slop = viewConfiguration.touchSlop
                        while (true) {
                            val change = awaitPointerEvent().changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed) break
                            val delta = change.position - down.position
                            if (!change.pressed) {
                                released = claimed && coverHorizontal(delta.x, delta.y)
                                if (released) velocity.addPosition(change.uptimeMillis, change.position)
                                break
                            }
                            if (!claimed) {
                                if (maxOf(kotlin.math.abs(delta.x), kotlin.math.abs(delta.y)) <= slop) continue
                                if (!coverHorizontal(delta.x, delta.y)) break
                                claimed = true
                                settle?.cancel()
                                move(delta.x - kotlin.math.sign(delta.x) * slop)
                            } else {
                                move(change.position.x - change.previousPosition.x)
                            }
                            velocity.addPosition(change.uptimeMillis, change.position)
                            change.consume()
                        }
                        if (!claimed) return@awaitEachGesture
                        val speed = if (released) velocity.calculateVelocity().x else 0f
                        val direction = CoverSwipe.direction(total, CoverSwipe.predicted(total, speed), widthPx)
                        if (released && direction != null && currentRef == ref && currentEpoch == playbackEpoch &&
                            currentIsCurrent() && currentCanGo(direction)
                        ) {
                            currentOnSwipe(direction)
                            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            settle?.cancel()
                            settle = scope.launch {
                                delay(CHANGE_WAIT_MS)
                                springBack(0f)
                            }
                        } else {
                            springBack(speed)
                        }
                    }
                }
                .pointerInput(ref, playbackEpoch, queueEpoch, tapEnabled, doubleTap, tripleTap) {
                    val sequence = CoverTapSequence(tapEnabled, doubleTap, tripleTap)
                    if (!sequence.enabled || ref == null) return@pointerInput
                    coroutineScope {
                        var pending: Job? = null
                        fun dispatch(action: String) {
                            if (currentRef != ref || currentEpoch != playbackEpoch || !currentIsCurrent()) return
                            if (action == "toggle") currentToggle(ref, playbackEpoch)
                            else if (action != "off") {
                                currentAction(action)
                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            }
                        }
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            pending?.cancel()
                            var accepted = false
                            val tap = CoverTapGesture(viewConfiguration.touchSlop, viewConfiguration.longPressTimeoutMillis)
                            // Do not consume DOWN or motion: swiping the cover or closing the player keeps ownership.
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    val interrupted = change.isConsumed || event.changes.any { it.pressed && it.id != down.id }
                                    val dx = change.position.x - down.position.x
                                    val dy = change.position.y - down.position.y
                                    val heldMs = change.uptimeMillis - down.uptimeMillis
                                    if (!change.pressed) {
                                        if (tap.release(dx, dy, heldMs, interrupted) && currentRef == ref &&
                                            currentEpoch == playbackEpoch && currentIsCurrent()
                                        ) {
                                            change.consume()
                                            accepted = true
                                            val action = sequence.release()
                                            if (action != null) dispatch(action)
                                            else pending = launch {
                                                delay(viewConfiguration.doubleTapTimeoutMillis)
                                                dispatch(sequence.finish())
                                            }
                                        }
                                        break
                                    }
                                    if (!tap.move(dx, dy, heldMs, interrupted)) break
                                    // A parent may consume a vertical drag later in this event's Main pass.
                                    val final = awaitPointerEvent(PointerEventPass.Final)
                                    if (final.changes.any { it.id == down.id && it.isConsumed }) break
                                }
                            } finally {
                                if (!accepted) sequence.cancel()
                                tap.cancel()
                            }
                        }
                    }
                }
                .semantics {
                    if (tapEnabled && ref != null) {
                        role = Role.Button
                        contentDescription = coverLabel
                        onClick(label = toggleLabel) {
                            if (currentRef != ref || currentEpoch != playbackEpoch || !currentIsCurrent()) false
                            else {
                                currentToggle(ref, playbackEpoch)
                                true
                            }
                        }
                    }
                },
        ) {
            if (showCard) {
                val shown = if (shiftRef == ref) shiftPx else 0f
                Box(
                    Modifier
                        .size(side)
                        .graphicsLayer { translationX = shown }
                        .shadow(
                            ShadowElevation,
                            shape,
                            ambientColor = Color.Black.copy(alpha = SHADOW_ALPHA),
                            spotColor = Color.Black.copy(alpha = SHADOW_ALPHA),
                        ),
                ) {
                    val motion = LocalCoverMotion.current
                    val point = remember(motion, ref, coverUrl, radius) {
                        if (motion == null || ref == null) null else CoverPoint(ref, radius)
                    }
                    StyledPlayerCover(coverUrl, side, radius, playing, Modifier.coverEnd(motion, point), point?.ready)
                }
            }
        }
    }
}
