package com.folzy.sonar.features.player

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.waveform.WaveformPeaks
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay

// Полоска перемотки полного плеера — порт ios/Sonar/Features/Player/PlayerSlider.swift (стиль «обычный») и timeRow из
// FullPlayerView.swift, размеры IOS_COMPACT Э5 п.1: полоска 4 dp (под пальцем 8), время `meta` под ней — слева сколько
// пройдено, справа длина трека. Палец — по всей высоте зоны 24 dp. Менять в обоих местах: размеры и время.

private val TouchHeight = 24.dp
private val BarHeight = 4.dp
private val BarHeightScrubbing = 8.dp
private const val TRACK_ALPHA = 0.18f
private const val SCRUB_ANIM_MS = 120

/** После отпускания полоска ещё держит место, куда перемотали, пока плеер не пришлёт новую позицию (тик — раз в 500 мс). */
private const val HOLD_AFTER_SEEK_MS = 700L

/**
 * @param position позиция воспроизведения, мс; читается только здесь — экран выше от тиков не перерисовывается.
 * @param onSeek Применить позицию только для исходного трека; false если трек успел смениться.
 */
@Composable
internal fun PlayerSlider(
    position: State<Long>,
    source: PlayerTimelineSource,
    onSeek: (PlayerTimelineSource, Long) -> Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    timelineCenter: (@Composable () -> Unit)? = null,
    waveform: WaveformPeaks? = null,
    playing: Boolean = false,
) {
    val durationMs = source.durationMs
    var scrub by remember(source, enabled) { mutableStateOf<Long?>(null) }
    var held by remember(source, enabled) { mutableStateOf<Long?>(null) }
    val currentSeek by rememberUpdatedState(onSeek)
    LaunchedEffect(source, enabled, held) {
        if (held == null) return@LaunchedEffect
        delay(HOLD_AFTER_SEEK_MS)
        held = null
    }

    val scrubbing = scrub != null
    val shownMs = scrub ?: held ?: position.value
    val fraction = PlayerTime.fraction(shownMs, durationMs)
    val barHeight by animateDpAsState(if (scrubbing) BarHeightScrubbing else BarHeight, tween(SCRUB_ANIM_MS), label = "slider-height")
    val description = t("Перемотка")
    val style = com.folzy.sonar.ui.theme.LocalMobileLook.current.text(com.folzy.sonar.ui.theme.MobileLook.SLIDER)

    Column(modifier) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(if (style == "wave_bars") 36.dp else TouchHeight)
                .semantics {
                    contentDescription = description
                    progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                    if (enabled && durationMs > 0) setProgress { requested ->
                        if (!requested.isFinite()) return@setProgress false
                        val target = PlayerTime.seekTarget(requested, durationMs)
                        currentSeek(source, target).also { if (it) held = target }
                    }
                }
                .pointerInput(source, enabled, position) {
                    if (!enabled || durationMs <= 0L) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val trackWidth = size.width
                        val gesture = PlayerTimelineGesture(
                            startMs = held ?: position.value,
                            durationMs = durationMs,
                            widthPx = trackWidth.toFloat(),
                            downX = down.position.x,
                            downY = down.position.y,
                            touchSlop = viewConfiguration.touchSlop,
                            longPressMs = viewConfiguration.longPressTimeoutMillis,
                            pixelsPerDp = density,
                        )
                        // DOWN is not consumed: parent vertical scroll / pull-to-close can still win slop.
                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                if (event.changes.any { it.id != down.id && it.pressed } || size.width != trackWidth) break
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed) break
                                val x = change.position.x
                                val y = change.position.y
                                if (!change.pressed) {
                                    val target = gesture.release(x, y, change.uptimeMillis - down.uptimeMillis)
                                    if (target != null) {
                                        change.consume()
                                        if (currentSeek(source, target)) held = target
                                    }
                                    break
                                }
                                val preview = gesture.move(x, y)
                                if (gesture.cancelled) break
                                if (preview != null) {
                                    change.consume()
                                    scrub = preview
                                } else {
                                    // An ancestor may have taken the movement later in the Main pass.
                                    val final = awaitPointerEvent(PointerEventPass.Final)
                                    if (final.changes.any { it.id == down.id && it.isConsumed }) break
                                }
                            }
                        } finally {
                            // OS cancellation, new pointerInput key (track/duration), or leaving composition.
                            gesture.cancel()
                            scrub = null
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            if (waveform != null) {
                WaveformTrack(waveform, fraction, if (style == "wave_bars") {
                    if (scrubbing) 34.dp else 28.dp
                } else barHeight + 14.dp)
            } else {
                PlayerSliderTrack(style, fraction, playing, source.trackRef, scrubbing, barHeight)
            }
        }
        PlayerTimeRow(shownMs, durationMs, timelineCenter)
    }
}

@Composable
private fun PlayerTimeRow(shownMs: Long, durationMs: Long, center: (@Composable () -> Unit)?) {
    val elapsed = PlayerTime.format(shownMs)
    val total = PlayerTime.format(durationMs)
    val style = TypeScale.meta.style(mono = true)
    val color = Theme.textSecondary
    val modifier = Modifier.fillMaxWidth().padding(top = Sp.s2)
    if (center == null) {
        Row(
            modifier,
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(elapsed, style = style, color = color, maxLines = 1)
            Text(total, style = style, color = color, maxLines = 1)
        }
        return
    }

    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val meter = with(density) {
        maxOf(measurer.measure(elapsed, style = style).size.width, measurer.measure(total, style = style).size.width).toDp()
    }
    BoxWithConstraints(modifier) {
        when (playerFooterLayout(maxWidth.value, meter.value, QueueFooterMinInlineWidth.value)) {
            PlayerFooterLayout.StackedTimes -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(elapsed, style = style, color = color, modifier = Modifier.align(Alignment.Start))
                Text(total, style = style, color = color, modifier = Modifier.align(Alignment.End))
                center()
            }
            PlayerFooterLayout.SeparateFooter -> Column(
                Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(elapsed, style = style, color = color, maxLines = 1)
                    Text(total, style = style, color = color, maxLines = 1)
                }
                center()
            }
            PlayerFooterLayout.Inline -> Row(
                Modifier.fillMaxWidth().heightIn(min = QueueFooterTouchHeight),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(elapsed, style = style, color = color, maxLines = 1, modifier = Modifier.width(meter))
                Box(Modifier.weight(1f).padding(horizontal = QueueFooterSideGap), contentAlignment = Alignment.Center) {
                    center()
                }
                Text(total, style = style, color = color, maxLines = 1, textAlign = TextAlign.End, modifier = Modifier.width(meter))
            }
        }
    }
}
