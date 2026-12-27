package com.folzy.sonar.ui.components

import android.os.SystemClock
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.toSize
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.CancellationException

internal val LocalCoverMotion = staticCompositionLocalOf<CoverMotion?> { null }

internal class CoverPoint(val ref: String, val radius: Dp) {
    var layout: LayoutCoordinates? = null
    var painter: Painter? = null
    val ready: (Painter) -> Unit = { painter = it }

    fun bounds(root: LayoutCoordinates?): Rect? {
        val coordinates = layout?.takeIf { it.isAttached } ?: return null
        if (root?.isAttached != true || root.findRootCoordinates() !== coordinates.findRootCoordinates()) return null
        val box = Rect(root.localPositionOf(coordinates, Offset.Zero), coordinates.size.toSize())
        return box.takeIf { !it.isEmpty && Rect(Offset.Zero, root.size.toSize()).overlaps(it) }
    }
}

internal class CoverHop(val ref: String, val full: Boolean, val from: Rect, val radius: Dp, val painter: Painter?)

internal class CoverMotion {
    var root: LayoutCoordinates? = null
    var mini: CoverPoint? = null
    var full: CoverPoint? = null
    var hop by mutableStateOf<CoverHop?>(null)
    var active by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)

    fun fullAlpha(ref: String): Float {
        val moving = hop
        // Обложка в карточке должна проявиться только вместе с уходом движущегося слоя.
        if (moving == null || !moving.full || moving.ref != ref) return 1f
        return ((progress - .95f) * 20f).coerceIn(0f, 1f)
    }

    fun launch(point: CoverPoint?, expand: Boolean) {
        cancel()
        val from = point?.bounds(root) ?: return
        hop = CoverHop(point.ref, expand, from, point.radius, point.painter)
    }

    fun cancel() {
        active = false
        progress = 0f
        hop = null
    }

    fun destination(route: CoverHop) = (if (route.full) full else mini)?.takeIf { it.ref == route.ref }
}

internal fun Modifier.coverRoot(motion: CoverMotion?): Modifier = if (motion == null) this else
    onGloballyPositioned { motion.root = it }.pointerInput(motion) {
        // Наблюдаем новый жест без захвата событий у перемотки, обложки или закрытия плеера.
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.any { it.changedToDownIgnoreConsumed() }) motion.cancel()
            }
        }
    }

internal fun Modifier.coverStart(point: CoverPoint?) = if (point == null) this else onPlaced { point.layout = it }

internal fun Modifier.coverMini(motion: CoverMotion?, point: CoverPoint?) =
    if (motion == null || point == null) this else onGloballyPositioned {
        point.layout = it
        motion.mini = point
    }.graphicsLayer {
        alpha = if (motion.active && motion.hop?.ref == point.ref) 0f else 1f
    }

internal fun Modifier.coverEnd(motion: CoverMotion?, point: CoverPoint?) =
    if (motion == null || point == null) this else onGloballyPositioned {
        point.layout = it
        motion.full = point
    }.graphicsLayer {
        alpha = motion.fullAlpha(point.ref)
    }

internal fun coverFrame(from: Rect, to: Rect, fraction: Float) = lerp(from, to, fraction.coerceIn(0f, 1f))

/** Слой живёт только во время движения и использует уже загруженную обложку. Дополнительного запроса Coil нет. */
@Composable
internal fun CoverTransfer(motion: CoverMotion?, playerOpen: Boolean, miniRef: String?) {
    val route = motion?.hop ?: return
    var destination by remember(route) { mutableStateOf<CoverPoint?>(null) }
    LaunchedEffect(route, playerOpen) {
        try {
            if (route.full != playerOpen) return@LaunchedEffect
            val until = SystemClock.uptimeMillis() + if (route.full) 180L else 600L
            while (motion.hop === route && SystemClock.uptimeMillis() < until) {
                withFrameNanos { }
                val point = motion.destination(route)
                if (point?.bounds(motion.root) == null) continue
                destination = point
                motion.active = true
                animate(0f, 1f, animationSpec = tween(if (route.full) 270 else 225, easing = FastOutSlowInEasing)) { value, _ ->
                    if (motion.hop !== route || motion.destination(route) !== point || point.bounds(motion.root) == null)
                        throw CancellationException()
                    motion.progress = value
                }
                break
            }
        } finally {
            if (motion.hop === route) motion.cancel()
        }
    }
    val target = destination ?: return
    if (route.ref != miniRef || !motion.active) return
    val bg = Theme.raised
    val ink = Theme.textTertiary
    val note = androidx.compose.ui.res.painterResource(com.folzy.sonar.R.drawable.ic_music)
    val clip = remember { Path() }
    Canvas(Modifier.fillMaxSize()) {
        val to = target.bounds(motion.root) ?: return@Canvas
        val p = motion.progress
        val box = coverFrame(route.from, to, p)
        val radius = route.radius.toPx() * (1 - p) + target.radius.toPx() * p
        val fade = if (route.full) 1f - motion.fullAlpha(route.ref) else 1f
        clip.reset()
        clip.addRoundRect(RoundRect(box, CornerRadius(radius)))
        clipPath(clip) {
            val image = target.painter ?: route.painter
            if (image == null) {
                drawRect(bg, alpha = fade)
                val icon = box.size.minDimension * 0.4f
                translate(box.center.x - icon / 2, box.center.y - icon / 2) {
                    with(note) { draw(Size(icon, icon), fade, androidx.compose.ui.graphics.ColorFilter.tint(ink)) }
                }
            } else {
                val intrinsic = image.intrinsicSize
                val ratio = if (intrinsic != Size.Unspecified && intrinsic.width > 0 && intrinsic.height > 0)
                    intrinsic.width / intrinsic.height else 1f
                val width = maxOf(box.width, box.height * ratio)
                val height = width / ratio
                translate(box.center.x - width / 2, box.center.y - height / 2) {
                    with(image) { draw(Size(width, height), alpha = fade) }
                }
            }
        }
    }
}
