package com.folzy.sonar.features.player

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
 * @param showCard рисовать ли карточку-обложку. Вид «Большой»: нет — обложка уже на весь экран (`PlayerLargeBackdrop`), а здесь
 * остаётся только прозрачная область под свайп соседних треков.
 */
@Composable
fun PlayerCover(
    ref: String?,
    coverUrl: String?,
    canGo: (SwipeDirection) -> Boolean,
    onSwipe: (SwipeDirection) -> Unit,
    modifier: Modifier = Modifier,
    showCard: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    val currentCanGo by rememberUpdatedState(canGo)
    val currentOnSwipe by rememberUpdatedState(onSwipe)
    val currentRef by rememberUpdatedState(ref)
    var shiftPx by remember { mutableFloatStateOf(0f) }
    // сдвиг принадлежит треку, на котором его начали: трек сменился — сдвиг не показываем уже в этом кадре
    var shiftRef by remember { mutableStateOf<String?>(null) }
    var settle by remember { mutableStateOf<Job?>(null) }
    var dragPx by remember { mutableFloatStateOf(0f) }

    // трек сменился (свайпом или сам): стоящая пружина и сдвиг больше не нужны
    LaunchedEffect(ref) {
        settle?.cancel()
        shiftPx = 0f
    }

    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val side: Dp = minOf(maxWidth - SideMargin * 2, maxHeight - VerticalMargin * 2).coerceAtLeast(0.dp)
        val widthPx = with(LocalDensity.current) { side.toPx() }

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

        val dragState = rememberDraggableState { delta ->
            dragPx += delta
            val direction = if (dragPx < 0) SwipeDirection.Left else SwipeDirection.Right
            shiftRef = currentRef
            shiftPx = CoverSwipe.offset(dragPx, widthPx, currentCanGo(direction))
        }
        val shape = RoundedCornerShape(CoverRadius)
        Box(
            (if (showCard) Modifier.size(side) else Modifier.fillMaxSize())
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    onDragStarted = {
                        settle?.cancel()
                        dragPx = 0f
                    },
                    onDragStopped = { velocity ->
                        val total = dragPx
                        dragPx = 0f
                        val direction = CoverSwipe.direction(total, CoverSwipe.predicted(total, velocity), widthPx)
                        if (direction != null && currentCanGo(direction)) {
                            // трек меняется сразу; обложка стоит, пока плеер не пришлёт новый, — тогда встаёт на место без сдвига
                            currentOnSwipe(direction)
                            settle?.cancel()
                            settle = scope.launch {
                                delay(CHANGE_WAIT_MS)
                                springBack(0f)
                            }
                        } else {
                            springBack(velocity)
                        }
                    },
                ),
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
                    CoverImage(coverUrl, side, CoverRadius)
                }
            }
        }
    }
}
