package com.folzy.sonar.app.root

import com.folzy.sonar.ui.components.CoverPoint
import com.folzy.sonar.ui.components.LocalCoverMotion
import com.folzy.sonar.ui.components.coverMini
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.painterResource
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.RoomCommand
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.rooms.RoomControl
import com.folzy.sonar.core.rooms.RoomGeneration
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomPlan
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.features.player.RoomControls
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.drawscope.Stroke
import com.folzy.sonar.features.player.miniCoverWash
import com.folzy.sonar.ui.theme.MobileLook
import com.folzy.sonar.ui.theme.LocalMobileLook
import com.folzy.sonar.features.player.PlayerSurfaceRole
import com.folzy.sonar.features.player.PlayerMatteSecondary
import com.folzy.sonar.features.player.playerSurface
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.Theme

// Мини-плеер — порт ios/Sonar/Features/Player/MiniPlayer.swift и MiniPlayerSurface (MiniStyle.swift), вид «Капсула»
// по умолчанию, компактный размер IOS_COMPACT Э4: обложка 40, название 15 semibold, исполнитель 13, ♥ и ⏯ с видимым значком 22 и Android-целью 48,
// полоска прогресса 2 внизу внутри. Размер и место задаёт `BottomChrome` (modifier), скругление — половина высоты.
// Менять в обоих местах: размеры и подложка.

/** Что показывает мини-плеер; `null` у вызывающего — мини-плеера нет (ничего не играет). */
data class MiniPlayerState(
    val title: String,
    val artist: String,
    val isPlaying: Boolean,
    val isLiked: Boolean,
    /** Доля трека 0..1; лямбда, чтобы позицию читала только полоска и перерисовывалась она одна, а не вся панель. */
    val progress: () -> Float,
    val coverUrl: String? = null,
    /** Играет ПК (пульт): под названием «Играет на {имя}» акцентом вместо исполнителя, ♥ нет (на iPhone — `RemoteMiniPlayer`). */
    val remoteName: String? = null,
    val toggleLabel: String? = null,
    val canToggle: Boolean = true,
    val roomReturn: MiniRoomReturn? = null,
    val trackRef: String? = null,
    val showPauseNote: Boolean = false,
    val queuePosition: Int = -1,
    val queueEpoch: Long = -1,
    val timelineEpoch: Long = -1,
) {
    internal fun withRoom(controls: RoomControls) = copy(
        artist = controls.pauseNote ?: artist,
        showPauseNote = controls.pauseNote != null,
        isPlaying = controls.playing,
        toggleLabel = controls.toggleLabel,
        canToggle = controls.canToggle,
    )
}

/** Доля трека 0..1; при неизвестной длине (0) — 0. */
fun playbackProgress(playback: PlaybackState): Float {
    val fraction = if (playback.durationMs > 0) playback.positionMs.toFloat() / playback.durationMs else 0f
    return fraction.coerceIn(0f, 1f)
}

/** Кнопка относится к посещению комнаты. Двойное нажатие не должно вернуть личную паузу. */
data class MiniRoomReturn(val roomId: String, val session: Long, val generation: RoomGeneration) {
    internal fun resume(live: RoomLive, context: String?, current: RoomGeneration) {
        if (generation != current || !live.localPaused.value || context != RoomContext.of(roomId)) return
        if (live.room.value?.let(RoomPlan::currentRef) == null) return
        live.transport(roomId, RoomCommand.SetPlaying(true), RoomControl.MiniPlayer, session)
    }
}

/** На личной паузе новый источник не открывается. Карточку берём из очереди комнаты без запуска плеера. */
internal fun projectMiniPlayer(
    current: MiniPlayerState?,
    context: String?,
    controls: RoomControls?,
    tracks: Map<String, Track>,
    session: Long,
    generation: RoomGeneration,
): MiniPlayerState? {
    if (controls == null) return current
    if (current != null) return current.withRoom(controls)
    if (!controls.localPaused || !controls.canToggle) return null
    val room = controls.room ?: return null
    if (RoomContext.of(room.id) != context) return null
    val ref = RoomPlan.currentRef(room) ?: return null
    val track = tracks[ref]
    return MiniPlayerState(
        title = track?.title?.takeIf { it.isNotBlank() } ?: t("Комната"),
        artist = controls.pauseNote.orEmpty(),
        showPauseNote = true,
        isPlaying = false,
        isLiked = false,
        progress = { 0f },
        coverUrl = track?.coverUrl,
        toggleLabel = controls.toggleLabel,
        roomReturn = MiniRoomReturn(room.id, session, generation),
    )
}

/**
 * Состояние мини-плеера из состояния плеера: нет трека — `null` (мини-плеера нет). [likedRefs] — ссылки треков в
 * Любимых. [progress] по умолчанию — доля из [playback] на момент вызова.
 */
fun miniPlayerState(
    playback: PlaybackState,
    likedRefs: Set<String>,
    progress: () -> Float = { playbackProgress(playback) },
): MiniPlayerState? {
    val track = playback.current ?: return null
    return MiniPlayerState(
        title = track.title,
        artist = track.artist,
        isPlaying = playback.isPlaying,
        isLiked = track.ref in likedRefs,
        progress = progress,
        coverUrl = track.coverUrl,
        trackRef = track.ref,
        queuePosition = playback.pos,
        queueEpoch = playback.queueLayoutEpoch,
        timelineEpoch = playback.timelineEpoch,
    )
}

private val CoverSide = 40.dp
private val CoverRadius = 8.dp
// Keep the 22dp drawing; reserve a real Android touch area, distinct from the capsule action.
private val ButtonSide = 48.dp
private val IconSide = 22.dp
private val ProgressHeight = 2.dp
private val ProgressBottom = 5.dp
private val RemoteIconSide = 12.dp
private val RemoteIconGap = 5.dp

/** Отступы строки: свёрнутый — теснее (как `compact` на iPhone). */
private val PadStartExpanded = Sp.s2
private val PadStartCompact = 6.dp
private val PadEndExpanded = 6.dp
private val PadEndCompact = Sp.s1
private val GapExpanded = 10.dp
private val GapCompact = Sp.s2

private const val BORDER_ALPHA = 0.08f
private const val SHADOW_ALPHA = 0.3f
private val ShadowElevation = 12.dp
private const val TRACK_ALPHA = 0.12f
private const val PROGRESS_SMOOTHING_MS = 250

private val TitleStyle = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
private val ArtistStyle = TextStyle(fontSize = 13.sp)

@Composable
fun MiniPlayer(
    state: MiniPlayerState,
    compact: Boolean,
    onOpen: () -> Unit,
    onToggleLike: () -> Unit,
    onTogglePlay: () -> Unit,
    modifier: Modifier = Modifier,
    onGesture: ((String) -> Boolean)? = null,
    neighbor: ((String) -> MiniPlayerState?)? = null,
) {
    // Без жестов (превью настроек/пульт) сохраняем обычную капсулу.
    if (onGesture == null) {
        MiniPlayerCard(state, compact, onOpen, onToggleLike, onTogglePlay, modifier)
        return
    }
    val motion = remember { MiniSwipeMotion() }
    val animate = com.folzy.sonar.features.player.rememberPlayerMotionAllowed()
    BoxWithConstraints(modifier) {
        val width = with(LocalDensity.current) { maxWidth.toPx() }
        val step = width + with(LocalDensity.current) { 8.dp.toPx() }
        val frame = motion.frame.takeIf { animate }
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer { clip = animate && motion.frame != null }
                .then(miniGestureModifier(state, onGesture, neighbor, motion, animate, width, step)),
        ) {
            MiniPlayerCard(frame?.current ?: state, compact, onOpen, onToggleLike, onTogglePlay,
                Modifier.fillMaxSize().graphicsLayer { translationX = if (animate) motion.shift else 0f },
                interactive = frame == null)
            frame?.left?.let { page ->
                MiniPlayerCard(page, compact, {}, {}, {}, Modifier.fillMaxSize()
                    .graphicsLayer { translationX = motion.shift + step }, interactive = false)
            }
            frame?.right?.let { page ->
                MiniPlayerCard(page, compact, {}, {}, {}, Modifier.fillMaxSize()
                    .graphicsLayer { translationX = motion.shift - step }, interactive = false)
            }
        }
    }
}

@Composable
private fun MiniPlayerCard(
    state: MiniPlayerState,
    compact: Boolean,
    onOpen: () -> Unit,
    onToggleLike: () -> Unit,
    onTogglePlay: () -> Unit,
    modifier: Modifier,
    interactive: Boolean = true,
) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val look = LocalMobileLook.current
    val style = look.mini
    val animate = look.flag(MobileLook.MOTION)
    val hasCover = style.shape != "hidden"
    val coverRadius = if (style.shape == "circle") CoverSide / 2 else CoverRadius
    val motion = LocalCoverMotion.current
    val point = androidx.compose.runtime.remember(motion, state.trackRef, state.coverUrl, hasCover, coverRadius, interactive) {
        if (!interactive || !hasCover || motion == null || state.trackRef == null) null else CoverPoint(state.trackRef, coverRadius)
    }
    BoxWithConstraints(modifier = modifier.then(
        if (interactive) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() },
    )) {
        val radius = MobileLook.radius(style.corners, maxHeight.value).dp
        // Высота капсулы задана нижней панелью. Обеим строкам нужно место над полоской прогресса.
        val oneLine = with(LocalDensity.current) {
            18.sp.toDp() + 16.sp.toDp() + 1.dp > maxHeight - (ProgressBottom + ProgressHeight) * 2
        }
        val shape = RoundedCornerShape(radius)
        val padStart = if (compact) PadStartCompact else PadStartExpanded
        val gap = if (compact) GapCompact else GapExpanded
        Box(
            Modifier
                .fillMaxSize()
                .shadow(ShadowElevation, shape, ambientColor = Color.Black.copy(SHADOW_ALPHA), spotColor = Color.Black.copy(SHADOW_ALPHA))
                .playerSurface(PlayerSurfaceRole.Mini, shape, themeFill = style.art == "theme")
                .then(if (style.art == "cover") Modifier.miniCoverWash() else Modifier)
                .border(1.dp, Theme.text.copy(alpha = BORDER_ALPHA), shape)
                .clip(shape)
                .clickable(enabled = interactive, role = Role.Button, onClickLabel = t("Открыть"), onClick = {
                    haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                    motion?.launch(point, expand = true)
                    onOpen()
                }),
        ) {
            val indicators = MobileLook.flags(style.progress)
            if ("fill" in indicators) MiniFill(state.progress)
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(start = padStart, end = if (compact) PadEndCompact else PadEndExpanded),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasCover) {
                    Box(Modifier.size(CoverSide)) {
                        CoverImage(state.coverUrl, CoverSide, coverRadius, Modifier.coverMini(motion, point), point?.ready)
                        if ("ring" in indicators) MiniRing(state.progress)
                    }
                    Spacer(Modifier.width(gap))
                }
                if (oneLine) {
                    val subtitle = state.remoteName?.let { t("Играет на {name}", mapOf("name" to it)) } ?: state.artist
                    val parts = if (state.remoteName != null || state.showPauseNote) listOf(subtitle, state.title)
                        else listOf(state.title, subtitle)
                    Text(parts.filter { it.isNotBlank() }.joinToString(" · "), modifier = Modifier.weight(1f),
                        style = TitleStyle, color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else Column(Modifier.weight(1f)) {
                    Text(state.title, style = TitleStyle, color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.remoteName != null) {
                        Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(painterResource(R.drawable.ic_computer), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(RemoteIconSide))
                            Spacer(Modifier.width(RemoteIconGap))
                            Text(
                                t("Играет на {name}", mapOf("name" to state.remoteName)),
                                style = ArtistStyle.copy(fontWeight = FontWeight.Medium),
                                color = Theme.accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        Text(state.artist, style = ArtistStyle, color = PlayerMatteSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 1.dp))
                    }
                }
                // зазор до кнопки едет вместе с ней: уезжающий лайк не оставляет пустого места
                AnimatedVisibility(
                    visible = !compact && state.remoteName == null && state.roomReturn == null,
                    enter = if (animate) fadeIn() + expandHorizontally() else androidx.compose.animation.EnterTransition.None,
                    exit = if (animate) fadeOut() + shrinkHorizontally() else androidx.compose.animation.ExitTransition.None,
                ) {
                    val liked = state.isLiked
                    Row {
                        Spacer(Modifier.width(gap))
                        MiniButton(
                            icon = if (liked) R.drawable.ic_heart_fill else R.drawable.ic_heart,
                            tint = if (liked) Theme.accent else Theme.text,
                            description = if (liked) t("Убрать из Любимых") else t("В Любимые"),
                            onClick = onToggleLike,
                            enabled = interactive,
                        )
                    }
                }
                Spacer(Modifier.width(gap))
                MiniButton(
                    icon = if (state.isPlaying) R.drawable.ic_pause_fill else R.drawable.ic_play_fill,
                    tint = if (state.canToggle) Theme.text else Theme.textTertiary,
                    description = state.toggleLabel ?: if (state.isPlaying) t("Пауза") else t("Играть"),
                    enabled = interactive && state.canToggle,
                    onClick = onTogglePlay,
                )
            }
            if ("line" in indicators) key(state.trackRef, state.queuePosition, state.queueEpoch, state.timelineEpoch) {
                ProgressLine(
                    progress = state.progress,
                    start = padStart + if (hasCover) CoverSide + gap else 0.dp,
                    end = maxOf(radius, Sp.s4),
                    modifier = Modifier.align(Alignment.BottomStart),
                )
            }
        }
    }
}

@Composable
private fun MiniRing(progress: () -> Float) {
    val ink = Theme.accent
    Canvas(Modifier.fillMaxSize().padding(1.dp)) {
        drawArc(ink.copy(alpha = .24f), -90f, 360f, false, style = Stroke(2.dp.toPx()))
        drawArc(ink, -90f, 360f * (progress().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f), false, style = Stroke(2.dp.toPx()))
    }
}

@Composable
private fun MiniFill(progress: () -> Float) {
    val tint = Theme.accent.copy(alpha = .14f)
    Canvas(Modifier.fillMaxSize()) {
        val fraction = progress().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        drawRect(tint, size = size.copy(width = size.width * fraction))
    }
}

@Composable
private fun MiniButton(icon: Int, tint: Color, description: String, onClick: () -> Unit, enabled: Boolean = true) {
    Box(
        Modifier.size(ButtonSide).clip(CircleShape).clickable(role = Role.Button, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = description, tint = tint, modifier = Modifier.size(IconSide))
    }
}

/** Полоска прогресса внутри капсулы: начинается там же, где название, справа — от скругления. */
@Composable
private fun ProgressLine(progress: () -> Float, start: Dp, end: Dp, modifier: Modifier = Modifier) {
    // позицию читаем здесь, а не в `MiniPlayer`: от тиков перерисовывается только полоска
    val shown by animateFloatAsState(progress().coerceIn(0f, 1f), tween(PROGRESS_SMOOTHING_MS, easing = LinearEasing), label = "mini-progress")
    Box(
        modifier
            .fillMaxWidth()
            .padding(start = start, end = end, bottom = ProgressBottom)
            .height(ProgressHeight)
            .clip(CircleShape)
            .background(Theme.text.copy(alpha = TRACK_ALPHA)),
    ) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(shown).background(Theme.accent))
    }
}

private val DemoState = MiniPlayerState(
    title = "Demo track", artist = "Demo artist", isPlaying = true, isLiked = true, progress = { 0.4f },
)

@Preview(widthDp = 360, heightDp = 80, showBackground = true, backgroundColor = 0xFF0E0E0E)
@Composable
private fun MiniPlayerPreview() {
    SonarTheme {
        MiniPlayer(DemoState, compact = false, onOpen = {}, onToggleLike = {}, onTogglePlay = {},
            modifier = Modifier.padding(Sp.s4).height(ChromeLayout.MINI_HEIGHT.dp))
    }
}

@Preview(widthDp = 360, heightDp = 80, showBackground = true, backgroundColor = 0xFF0E0E0E)
@Composable
private fun MiniPlayerCompactPreview() {
    SonarTheme {
        MiniPlayer(DemoState, compact = true, onOpen = {}, onToggleLike = {}, onTogglePlay = {},
            modifier = Modifier.padding(Sp.s4).height(ChromeLayout.CIRCLE.dp))
    }
}
