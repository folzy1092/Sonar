package com.folzy.sonar.features.player

import com.folzy.sonar.ui.components.CoverPoint
import com.folzy.sonar.ui.components.LocalCoverMotion
import com.folzy.sonar.ui.components.coverEnd
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.player.blend.BlendScreensLogic
import com.folzy.sonar.features.player.blend.rememberBlendRemoteOff
import com.folzy.sonar.features.player.blend.rememberBlendPrefs
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.LocalTrackMenu
import com.folzy.sonar.ui.theme.LocalTypeGrid
import com.folzy.sonar.ui.theme.LocalMobileLook
import com.folzy.sonar.ui.theme.MobileLook
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeGrid
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Полноэкранный плеер — порт `FullPlayerView` iPhone (`Features/Player/FullPlayerView.swift`, IOS_COMPACT Э5): чип
// источника сверху (тап — очередь), обложка со свайпом, название и ♥, полоска, кнопки, «Далее», нижний ряд «Т» / «Звук».
// Менять в обоих местах: состав и порядок блоков, поля 28 под обложкой, порог закрытия смахиванием. Режим текста и
// лист скорости рисуют другие части (`lyricsContent`, `speedSheet`), здесь только место под них.

private val CoverTopGap = 0.dp
private val SideInset = 28.dp
private val HeaderInset = 16.dp
private val BottomGap = 10.dp
private const val HEADER_ZONE_DP = 64
private const val BACKGROUND_FADE = 0.7f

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
 * @param speedSheet прежние скорость, тон и таймер; из них EQ открывает общую панель плеера.
 */
@Composable
fun FullPlayerScreen(
    player: PlayerController,
    onClose: () -> Unit,
    lyricsContent: @Composable (Modifier) -> Unit,
    speedSheet: @Composable (onOpenEqualizer: () -> Unit, onDismiss: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val remoteUi = RemoteGraph.controller.ui
    val remoteActive by remember { remoteUi.map { it.isActive }.distinctUntilChanged() }.collectAsState(remoteUi.value.isActive)
    var showDevices by rememberSaveable { mutableStateOf(false) }
    if (remoteActive) {
        RemotePlayerScreen(onClose = onClose, onDevices = { showDevices = true }, modifier = modifier)
    } else {
        LocalFullPlayerScreen(player, onClose, lyricsContent, speedSheet, modifier)
    }
    if (showDevices) DevicePickerSheet(onDismiss = { showDevices = false })
}

@Composable
private fun LocalFullPlayerScreen(
    player: PlayerController,
    onClose: () -> Unit,
    lyricsContent: @Composable (Modifier) -> Unit,
    speedSheet: @Composable (onOpenEqualizer: () -> Unit, onDismiss: () -> Unit) -> Unit,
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
    var showQueue by rememberSaveable { mutableStateOf(false) }
    var quickPanel by rememberSaveable { mutableStateOf(PlayerQuickPanel.Closed) }
    val sound by player.sound.collectAsState()
    val heardRate by player.heardRate.collectAsState()
    val room = roomControls(state.context)
    val blendRating by player.blendRating.collectAsState()
    val (blendPrefs, _) = rememberBlendPrefs()
    val blendOff = rememberBlendRemoteOff()
    val visiblePanel = quickPanel.available(blendOff)
    LaunchedEffect(blendOff) { if (blendOff) quickPanel = quickPanel.available(true) }
    val partyTitle by SonarApp.blendParty.title.collectAsState()
    val track = state.current

    LaunchedEffect(track == null) { if (track == null) onClose() }
    if (track == null) return

    val togglePlayback = remember(player) { player::toggle }
    val transportScroll = rememberScrollState()

    val lyricsOpen = lyrics.open
    val grid = LocalTypeGrid.current.enabled
    val look = LocalMobileLook.current
    val style = look.text(MobileLook.PLAYER_STYLE)
    val separateCover = grid || style != "large"
    val background = if (style == "large") "cover_color" else look.text(MobileLook.PLAYER_BG)
    val gradientTop = when {
        lyricsOpen -> Theme.tint
        background == "none" -> Theme.background
        else -> playerSurfaceTint(PlayerSurfaceRole.Queue)
    }
    val density = LocalDensity.current
    val headerZone = with(density) { WindowInsets.statusBars.getTop(density) + HEADER_ZONE_DP.dp.toPx() }
    val closeDrag = rememberCloseDrag(if (lyricsOpen) headerZone else Float.MAX_VALUE, onClose)
    val openMenu: () -> Unit = { trackMenu?.openPlayer(track) }
    val upNext = state.nextTrackPreview

    PlayerPullSurface(
        modifier = modifier,
        pull = closeDrag,
        gesture = closeDrag.modifier,
        backdrop = Modifier.background(
            Brush.verticalGradient(0f to gradientTop, BACKGROUND_FADE to Theme.background, 1f to Theme.background),
        ),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Подложка уходит под системные панели, колонки измеряем по месту, оставшемуся между ними.
            val safe = WindowInsets.safeDrawing
            val direction = LocalLayoutDirection.current
            val width = with(density) {
                (constraints.maxWidth - safe.getLeft(this, direction) - safe.getRight(this, direction)).toDp()
            }
            val height = with(density) {
                (constraints.maxHeight - safe.getTop(this) - safe.getBottom(this)).toDp()
            }
            val split = splitPlayer(width.value, height.value)
            val backdrop = playerBackdrop(split, separateCover, lyricsOpen)
            if (!lyricsOpen && background == "cover_blur") PlayerBlurredBackground()
            if (backdrop == PlayerBackdropKind.Artwork) {
                val motion = LocalCoverMotion.current
                val end = remember(motion, track.ref, track.coverUrl) {
                    if (motion == null) null else CoverPoint(track.ref, 0.dp)
                }
                PlayerLargeBackdrop(track.coverUrl, Modifier.fillMaxSize().coverEnd(motion, end))
            }
            ProvidePlayerBackdrop(backdrop) {
                val short = height < 520.dp || density.fontScale >= 1.35f
                val compactArt = (height * 0.36f).coerceIn(148.dp, 300.dp)
                val artwork: @Composable (Modifier) -> Unit = { size ->
                    if (lyricsOpen) lyricsContent(size) else {
                        val coverEpoch = state.timelineEpoch
                        val left = com.folzy.sonar.features.settings.coverSwipeAction(true)
                        val right = com.folzy.sonar.features.settings.coverSwipeAction(false)
                        fun action(d: SwipeDirection) = if (d == SwipeDirection.Left) left else right
                        PlayerCover(
                            ref = track.ref,
                            coverUrl = track.coverUrl,
                            queueEpoch = state.queueLayoutEpoch,
                            canGo = { direction ->
                                val live = player.state.value
                                when (action(direction)) {
                                    "next" -> room?.canNext ?: CoverSwipe.hasNeighbor(SwipeDirection.Left, live)
                                    "previous" -> room?.canPrevious ?: CoverSwipe.hasNeighbor(SwipeDirection.Right, live)
                                    "like" -> room == null && !live.isRecap
                                    else -> false
                                }
                            },
                            onSwipe = { direction ->
                                when (action(direction)) {
                                    "next" -> player.next()
                                    "previous" -> if (room != null) player.previous()
                                        else player.jumpToQueueRow(state.pos - 1, state.queueLayoutEpoch)
                                    "like" -> player.toggleLike()
                                    else -> Unit
                                }
                            },
                            onGesture = { gesture ->
                                val live = player.state.value
                                when (gesture) {
                                    "like" -> if (room == null && !live.isRecap && !com.folzy.sonar.SonarApp.library.isLiked(track)) player.toggleLike()
                                    "next" -> if (room?.canNext ?: CoverSwipe.hasNeighbor(SwipeDirection.Left, live)) player.next()
                                    "previous" -> if (room?.canPrevious ?: CoverSwipe.hasNeighbor(SwipeDirection.Right, live)) {
                                        if (room != null) player.previous()
                                        else player.jumpToQueueRow(live.pos - 1, live.queueLayoutEpoch)
                                    }
                                }
                            },
                            playbackEpoch = coverEpoch,
                            playing = state.isPlaying,
                            onToggle = player::toggleIfCurrent,
                            isCurrent = {
                                val live = player.state.value
                                live.current?.ref == track.ref && live.timelineEpoch == coverEpoch &&
                                    live.pos == state.pos && live.context == state.context &&
                                    live.queueLayoutEpoch == state.queueLayoutEpoch
                            },
                            modifier = size.padding(top = CoverTopGap),
                            showCard = split || separateCover,
                        )
                    }
                }
                val transport: @Composable () -> Unit = {
                    if (!lyricsOpen) {
                        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = SideInset, vertical = Sp.s3)) {
                            PlayerTitleBlock(
                                track = track,
                                liked = track.ref in liked,
                                onToggleLike = player::toggleLike,
                                titleSize = if (grid) TypeGrid.titleSize(maxWidth.value, density.fontScale) else TitleFit.MAX_SP,
                            )
                        }
                    }
                    Column(Modifier.padding(horizontal = SideInset)) {
                        if (!lyricsOpen) CurrentWaveReason(player, state)
                        PlayerSlider(
                            position = position,
                            source = PlayerTimelineSource(
                                track.ref, state.durationMs, epoch = state.timelineEpoch, queuePosition = state.pos, context = state.context,
                            ),
                            enabled = !state.isLoading && room?.canSeek != false,
                            waveform = rememberPlayerWaveform(state),
                            playing = state.isPlaying,
                            timelineCenter = if (room?.pauseNote != null) ({
                                Text(room.pauseNote.orEmpty(), color = Theme.textSecondary, style = TypeScale.small.style())
                            }) else if (upNext == null || !com.folzy.sonar.features.settings.ChromeOption.Preview.observe()) null else ({
                                val blend by player.blend.collectAsState()
                                val plan = blend.next
                                val cue by remember(plan, blend.phase, blend.on, blend.failed, blendOff, track.ref,
                                    upNext.ref, state.durationMs, position) {
                                    derivedStateOf {
                                        if (plan == null || !blend.on || blendOff || blend.failed) null
                                        else PlayerTime.blendCue(blend.phase, track.ref, upNext.ref, plan.from,
                                            plan.to, plan.plan.outMs, position.value, state.durationMs)
                                    }
                                }
                                PlayerQueueFooter(upNext, onOpenQueue = { showQueue = true }, cue = cue)
                            }),
                            onSeek = { source, ms ->
                                val current = player.state.value
                                val epoch = source.epoch
                                val matches = epoch != null && current.timelineEpoch == epoch && !current.isLoading &&
                                    current.current?.ref == source.trackRef && current.pos == source.queuePosition &&
                                    current.context == source.context && current.durationMs == source.durationMs && source.durationMs > 0
                                if (matches && epoch != null) {
                                    player.seekTimeline(ms, source.trackRef, current.pos, source.context, source.durationMs, epoch)
                                }
                                matches
                            },
                        )
                        PlayerControls(
                            shuffle = state.shuffle && room == null,
                            room = room,
                            repeat = state.repeat,
                            isPlaying = state.isPlaying,
                            onShuffle = { player.setShuffle(!state.shuffle) },
                            onPrevious = player::previous,
                            onToggle = togglePlayback,
                            onNext = player::next,
                            onRepeat = { player.setRepeat(state.repeat.next) },
                            onStopLyricsLoop = state.lyricsLoop?.let { loop -> { player.setLyricsLoop(loop, false) } },
                        )
                        PlayerBottomRow(
                            lyricsOpen = lyricsOpen,
                            blendOn = !blendOff && BlendScreensLogic.isOn(blendPrefs.enabled, partyTitle, state.context),
                            rate = room?.room?.rate ?: SoundSheetLogic.shownRate(sound, rateDrag = null, heard = heardRate),
                            roomSpeed = room?.speedLabel(),
                            ratingWaiting = blendRating.waiting,
                            onLyrics = { lyrics.set(!lyricsOpen) },
                            onSound = { quickPanel = PlayerQuickPanel.openSound() },
                            onSpeed = { quickPanel = PlayerQuickPanel.Speed },
                        )
                    }
                    Spacer(Modifier.height(BottomGap))
                }
                Column(Modifier.fillMaxSize().windowInsetsPadding(safe)) {
                    if (lyricsOpen) {
                        PlayerLyricsTopBar(
                            track = track,
                            onClose = onClose,
                            onBackToCover = { lyrics.set(false) },
                            onMenu = openMenu,
                            modifier = Modifier.padding(horizontal = HeaderInset, vertical = Sp.s1),
                        )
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
                    }
                    if (split) {
                        Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            artwork(Modifier.weight(1f).fillMaxHeight())
                            Column(Modifier.weight(1.1f).verticalScroll(transportScroll)) { transport() }
                        }
                    } else if (separateCover && !lyricsOpen && short) {
                        // На коротком экране сохраняем место для обложки и даём прокрутить до нижних кнопок.
                        Column(Modifier.weight(1f).verticalScroll(transportScroll)) {
                            artwork(Modifier.fillMaxWidth().height(compactArt))
                            transport()
                        }
                    } else {
                        artwork(Modifier.weight(1f).fillMaxWidth())
                        transport()
                    }
                }
            }
        }
    }

    if (showQueue) QueueSheet(player) { showQueue = false }
    val completedSet by com.folzy.sonar.playback.blend.playedSet.finished.collectAsState()
    if (completedSet != null && !state.isPlaying && !showQueue && !blendOff && visiblePanel == PlayerQuickPanel.Closed &&
        !lyricsOpen && com.folzy.sonar.playback.PlaybackCommands.forwarder?.isActive != true) {
        com.folzy.sonar.features.player.blend.CompletedSet()
    }
    when (visiblePanel) {
        PlayerQuickPanel.Closed -> Unit
        PlayerQuickPanel.Speed -> speedSheet(
            { quickPanel = PlayerQuickPanel.openSound() },
            { quickPanel = PlayerQuickPanel.Closed },
        )
        PlayerQuickPanel.Equalizer, PlayerQuickPanel.Blend -> PlayerSoundPanel(
            player = player,
            section = visiblePanel,
            blendOff = blendOff,
            onSelect = { quickPanel = it.available(blendOff) },
            onDismiss = { quickPanel = PlayerQuickPanel.Closed },
        )
    }
}

@Composable
private fun CurrentWaveReason(player: PlayerController, state: com.folzy.sonar.playback.PlaybackState) {
    if (!com.folzy.sonar.features.settings.mobileFlag(com.folzy.sonar.features.settings.MobileOption.WHY, false)) return
    val privacy = com.folzy.sonar.playback.privateListening
    if (privacy.state.collectAsState().value.active || !privacy.publicSince(state.visibilityMark) || state.isRecap) return
    val wave by player.waveState.collectAsState()
    if (!wave.active || wave.loading || state.isLoading || state.waitingForAudio || state.pos !in state.queueOrigins.automatic || state.pos in state.queueOrigins.manual) return
    val ref = state.current?.ref ?: return
    val reason = wave.reasons[ref] ?: return
    Text(t(reason.text), style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 2,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
}
