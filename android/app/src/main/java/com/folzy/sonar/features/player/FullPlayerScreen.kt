package com.folzy.sonar.features.player

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.player.blend.BlendScreensLogic
import com.folzy.sonar.features.player.blend.BlendSheet
import com.folzy.sonar.features.player.blend.rememberBlendRemoteOff
import com.folzy.sonar.features.player.blend.rememberBlendPrefs
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.LocalTrackMenu
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

// Полноэкранный плеер — порт `FullPlayerView` iPhone (`Features/Player/FullPlayerView.swift`, IOS_COMPACT Э5): чип
// источника сверху (тап — очередь), обложка со свайпом, название и ♥, полоска, кнопки, «Далее», нижний ряд «Т» / «Звук».
// Менять в обоих местах: состав и порядок блоков, поля 28 под обложкой, порог закрытия смахиванием. Режим текста и
// лист «Звук» рисуют другие части (`lyricsContent`, `soundSheet`), здесь только место под них.

private val CoverTopGap = 0.dp
private val SideInset = 28.dp
private val HeaderInset = 16.dp
private val BottomGap = 10.dp
private const val HEADER_ZONE_DP = 64
private const val BACKGROUND_FADE = 0.7f
private const val SPRING_DAMPING = 0.84f
private const val SPRING_STIFFNESS = 220f

private const val PREFS = "sonar_player"
private const val LYRICS_OPEN_KEY = "player.lyrics_open"

/** Открыт ли режим текста: живёт в SharedPreferences, переживает закрытие плеера и перезапуск (`player.lyrics_open`). */
private class LyricsOpenFlag(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    var open by mutableStateOf(prefs.getBoolean(LYRICS_OPEN_KEY, false))
        private set

    fun set(value: Boolean) {
        open = value
        prefs.edit().putBoolean(LYRICS_OPEN_KEY, value).apply()
    }
}

/**
 * Играет ПК (пульт `RemoteController.ui.isActive`) — вместо локального плеера экран пульта (`RemotePlayerScreen`), как
 * `FullPlayerView` на iPhone; лист «Где играть» живёт здесь, чтобы им владел один экран из двух.
 * @param lyricsContent вместо обложки при открытом тексте (получает место под обложку).
 * @param soundSheet лист «Звук»; [soundSheet] вызывается, пока он открыт, `onDismiss` скрывает его.
 */
@Composable
fun FullPlayerScreen(
    player: PlayerController,
    onClose: () -> Unit,
    lyricsContent: @Composable (Modifier) -> Unit,
    soundSheet: @Composable (onDismiss: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val remoteUi = RemoteGraph.controller.ui
    val remoteActive by remember { remoteUi.map { it.isActive }.distinctUntilChanged() }.collectAsState(remoteUi.value.isActive)
    var showDevices by remember { mutableStateOf(false) }
    if (remoteActive) {
        RemotePlayerScreen(onClose = onClose, onDevices = { showDevices = true }, modifier = modifier)
    } else {
        LocalFullPlayerScreen(player, onClose, lyricsContent, soundSheet, modifier)
    }
    if (showDevices) DevicePickerSheet(onDismiss = { showDevices = false })
}

@Composable
private fun LocalFullPlayerScreen(
    player: PlayerController,
    onClose: () -> Unit,
    lyricsContent: @Composable (Modifier) -> Unit,
    soundSheet: @Composable (onDismiss: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    // экран слушает состояние без позиции, а позицию читает только полоска: тик раз в 500 мс не перерисовывает всё
    val state by remember(player) { player.state.map { it.withoutPosition() }.distinctUntilChanged() }
        .collectAsState(player.state.value.withoutPosition())
    val position = remember(player) { player.state.map { it.positionMs }.distinctUntilChanged() }
        .collectAsState(player.state.value.positionMs)
    val liked by player.liked.collectAsState()
    val appContext = LocalContext.current.applicationContext
    val lyrics = remember { LyricsOpenFlag(appContext) }
    val trackMenu = LocalTrackMenu.current
    var showQueue by remember { mutableStateOf(false) }
    var showSound by remember { mutableStateOf(false) }
    var showBlend by remember { mutableStateOf(false) }
    val blendRating by player.blendRating.collectAsState()
    val (blendPrefs, _) = rememberBlendPrefs()
    val blendOff = rememberBlendRemoteOff()
    val partyTitle by SonarApp.blendParty.title.collectAsState()
    val track = state.current

    BackHandler(onBack = onClose)
    LaunchedEffect(track == null) { if (track == null) onClose() }
    if (track == null) return

    val lyricsOpen = lyrics.open
    val density = LocalDensity.current
    val headerZone = with(density) { WindowInsets.statusBars.getTop(density) + HEADER_ZONE_DP.dp.toPx() }
    val closeDrag = rememberCloseDrag(if (lyricsOpen) headerZone else Float.MAX_VALUE, onClose)
    val openMenu: () -> Unit = { trackMenu?.open(track, null) }
    val upNext = state.upcoming.firstOrNull()

    Box(
        modifier
            .fillMaxSize()
            // вид «Большой»: обложка на весь экран (`PlayerLargeBackdrop`); при тексте песни — прежний градиент (на светлой обложке текст нечитаем)
            .then(
                if (lyricsOpen) {
                    Modifier.background(Brush.verticalGradient(0f to Theme.tint, BACKGROUND_FADE to Theme.background, 1f to Theme.background))
                } else {
                    Modifier.background(Color.Black)
                },
            )
            // тапы не проваливаются на экран под плеером
            .pointerInput(Unit) { detectTapGestures { } }
            .then(closeDrag.modifier),
    ) {
        if (!lyricsOpen) PlayerLargeBackdrop(track.coverUrl, Modifier.fillMaxSize())
        Column(
            Modifier
                .fillMaxSize()
                .graphicsLayer { translationY = closeDrag.offset() }
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            if (lyricsOpen) {
                PlayerLyricsTopBar(
                    track = track,
                    onClose = onClose,
                    onBackToCover = { lyrics.set(false) },
                    onMenu = openMenu,
                    modifier = Modifier.padding(horizontal = HeaderInset, vertical = Sp.s1),
                )
                lyricsContent(Modifier.weight(1f).fillMaxWidth())
            } else {
                PlayerTopBar(
                    contextLabel = PlayerContext.label(state.contextLabel, t("Очередь")),
                    contextIcon = PlayerContext.icon(state.context, likedLabel = t("Любимые"), mixLabel = t("Sonar Mix")),
                    hasTrack = true,
                    onClose = onClose,
                    onQueue = { showQueue = true },
                    onMenu = openMenu,
                    modifier = Modifier.padding(horizontal = HeaderInset, vertical = Sp.s1),
                )
                PlayerCover(
                    ref = track.ref,
                    coverUrl = track.coverUrl,
                    canGo = { CoverSwipe.hasNeighbor(it, state) },
                    onSwipe = { direction ->
                        when (direction) {
                            SwipeDirection.Left -> player.next()
                            SwipeDirection.Right -> player.jumpTo(state.pos - 1)
                        }
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(top = CoverTopGap),
                    showCard = false,
                )
                PlayerTitleBlock(
                    track = track,
                    liked = track.ref in liked,
                    onToggleLike = player::toggleLike,
                    modifier = Modifier.padding(horizontal = SideInset, vertical = Sp.s3),
                )
            }
            Column(Modifier.padding(horizontal = SideInset)) {
                PlayerSlider(position = position, durationMs = state.durationMs, onSeek = player::seek)
                PlayerControls(
                    shuffle = state.shuffle,
                    repeat = state.repeat,
                    isPlaying = state.isPlaying,
                    onShuffle = { player.setShuffle(!state.shuffle) },
                    onPrevious = player::previous,
                    onToggle = player::toggle,
                    onNext = player::next,
                    onRepeat = { player.setRepeat(state.repeat.next) },
                )
                if (!lyricsOpen) PlayerUpNext(upNext, onClick = { showQueue = true })
                PlayerBottomRow(
                    lyricsOpen = lyricsOpen,
                    blendOn = !blendOff && BlendScreensLogic.isOn(blendPrefs.enabled, partyTitle, state.context),
                    blendOff = blendOff,
                    ratingWaiting = blendRating.waiting,
                    onLyrics = { lyrics.set(!lyricsOpen) },
                    onSound = { showSound = true },
                    onBlend = { showBlend = true },
                )
            }
            Spacer(Modifier.height(BottomGap))
        }
    }

    if (showQueue) QueueSheet(player) { showQueue = false }
    if (showSound) soundSheet { showSound = false }
    if (showBlend && !blendOff) BlendSheet(player) { showBlend = false }
}

/** Смахивание плеера вниз: [offset] — текущий сдвиг, [modifier] ловит вертикальный жест (порог — [PlayerClose]). */
private class CloseDrag(val modifier: Modifier, val offset: () -> Float)

/** Жест начинается только в верхней зоне [zonePx] (в режиме текста: дальше вниз листает текст). */
@Composable
private fun rememberCloseDrag(zonePx: Float, onClose: () -> Unit): CloseDrag {
    val scope = rememberCoroutineScope()
    val shift = remember { Animatable(0f) }
    val threshold = with(LocalDensity.current) { PlayerClose.CLOSE_DISTANCE_DP.dp.toPx() }
    val currentClose by rememberUpdatedState(onClose)
    val drag = Modifier.pointerInput(zonePx, threshold) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.position.y > zonePx) return@awaitEachGesture
            val slop = awaitVerticalTouchSlopOrCancellation(down.id) { change, over ->
                change.consume()
                scope.launch(start = CoroutineStart.UNDISPATCHED) { shift.snapTo((shift.value + over).coerceAtLeast(0f)) }
            } ?: return@awaitEachGesture
            verticalDrag(slop.id) { change ->
                change.consume()
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    shift.snapTo((shift.value + change.positionChange().y).coerceAtLeast(0f))
                }
            }
            if (PlayerClose.shouldClose(shift.value, dx = 0f, threshold = threshold)) {
                currentClose()
            } else {
                scope.launch { shift.animateTo(0f, spring(SPRING_DAMPING, SPRING_STIFFNESS)) }
            }
        }
    }
    return remember(drag) { CloseDrag(drag) { shift.value } }
}
