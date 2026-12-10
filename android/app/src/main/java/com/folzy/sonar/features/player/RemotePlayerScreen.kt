package com.folzy.sonar.features.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.app.root.MiniPlayerState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.remote.RemoteCommand
import com.folzy.sonar.core.remote.RemoteUiState
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Полный плеер в режиме пульта — порт `RemotePlayerView` iPhone (`ios/Sonar/Features/Player/RemotePlayerView.swift`): показывает и
// переключает то, что играет на ПК («Играет на …»). Звук на ПК; позицию досчитываем своими часами между `state`. Повтор и
// перемешивание только показываем (их меняют на ПК), очередь «Далее» — тап играет трек на ПК. Мини-плеер пульта — тоже здесь
// (`collectRemoteMiniState`: тот же вид, что у локального, плюс «Играет на ПК»). **Менять в обоих местах: iOS, Android.**

private val SideInset = 18.dp
private val CoverMax = 340.dp
private val CoverRadius = 22.dp
private val CoverShadow = 24.dp
private val TopBarHeight = 44.dp
private val ChipHeight = 40.dp
private val ChipIcon = 15.dp
private val ChipSpinner = 14.dp
private val PlaySide = 72.dp
private val PlayIcon = 34.dp
private val SkipSide = 56.dp
private val SkipIcon = 30.dp
private val StateIconSide = 24.dp
private val ControlsHeight = 88.dp
private val VolumeHeight = 56.dp
private val WaveHeight = 52.dp
private val QueueCoverSide = 44.dp
private val QueueCoverRadius = 8.dp
private const val DRAG_CLOSE_DP = 140f
private const val PLATE_ALPHA = 0.1f
private const val OFF_ALPHA = 0.6f
private const val COVER_SHADOW_ALPHA = 0.35f
private const val BACKGROUND_FADE = 0.7f
private const val POSITION_TICK_MS = 500L
private const val MINI_TICK_MS = 1000L

@Composable
fun RemotePlayerScreen(onClose: () -> Unit, onDevices: () -> Unit, modifier: Modifier = Modifier) {
    val controller = RemoteGraph.controller
    val ui by controller.ui.collectAsState()
    val state = ui.state
    val position = rememberRemotePosition(ui)
    val density = LocalDensity.current
    val closeThreshold = with(density) { DRAG_CLOSE_DP.dp.toPx() }
    var dragDown by remember { mutableFloatStateOf(0f) }

    BackHandler(onBack = onClose)
    LaunchedEffect(Unit) { controller.reconnectIfNeeded() }

    Box(
        modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(0f to Theme.tint, BACKGROUND_FADE to Theme.background, 1f to Theme.background))
            // тапы не проваливаются на экран под плеером
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .graphicsLayer { translationY = dragDown.coerceAtLeast(0f) }
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SideInset)
                .padding(bottom = Sp.s5),
        ) {
            RemoteTopBar(ui, onClose, onDevices)
            RemoteCover(
                track = state?.track,
                modifier = Modifier
                    .padding(top = Sp.s4 + 2.dp)
                    .pointerInput(closeThreshold) {
                        // вниз — закрыть плеер, как у обычного
                        detectVerticalDragGestures(
                            onDragEnd = {
                                if (PlayerClose.shouldClose(dragDown, dx = 0f, threshold = closeThreshold)) onClose()
                                dragDown = 0f
                            },
                            onDragCancel = { dragDown = 0f },
                        ) { change, delta ->
                            change.consume()
                            dragDown = (dragDown + delta).coerceAtLeast(0f)
                        }
                    },
            )
            RemoteTitle(state?.track, Modifier.padding(top = Sp.s5 - 2.dp))
            if (RemotePlayerLogic.showsProgress(state)) {
                PlayerSlider(
                    position = position,
                    durationMs = state?.durationMs?.toLong() ?: 0L,
                    onSeek = { controller.send(RemoteCommand.Seek(it.toInt())) },
                    modifier = Modifier.padding(top = Sp.s4 + 2.dp),
                )
            }
            RemoteControls(ui, Modifier.padding(top = Sp.s4))
            RemoteVolume(ui, Modifier.padding(top = Sp.s4))
            RemoteQueue(ui, Modifier.padding(top = Sp.s5 - 2.dp))
        }
    }
}

/** Позиция трека на ПК, мс: ПК прислал `state`, между ними идём своими часами раз в полсекунды (читает только полоска). */
@Composable
private fun rememberRemotePosition(ui: RemoteUiState): State<Long> {
    val latest = rememberUpdatedState(ui)
    val position = remember { mutableLongStateOf(0L) }
    LaunchedEffect(ui.receivedAtMs, ui.state?.positionMs, ui.state?.playing) {
        while (true) {
            position.longValue = RemotePlayerLogic.positionMs(latest.value, System.currentTimeMillis())
            delay(POSITION_TICK_MS)
        }
    }
    return position
}

/** ⌄ слева, чип «Играет на {ПК}» по центру (пока связи нет — с колесом), «Где играть» справа. */
@Composable
private fun RemoteTopBar(ui: RemoteUiState, onClose: () -> Unit, onDevices: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = TopBarHeight), verticalAlignment = Alignment.CenterVertically) {
        PlayerIconButton(R.drawable.ic_chevron_down, t("Свернуть"), onClose, iconSide = 28.dp)
        Box(Modifier.weight(1f).padding(horizontal = Sp.s2), contentAlignment = Alignment.Center) {
            Row(
                Modifier
                    .heightIn(min = ChipHeight)
                    .clip(CircleShape)
                    .background(Theme.text.copy(alpha = PLATE_ALPHA), CircleShape)
                    .padding(horizontal = Sp.s4),
                horizontalArrangement = Arrangement.spacedBy(Sp.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_computer), contentDescription = null, tint = Theme.text, modifier = Modifier.size(ChipIcon))
                Text(
                    RemotePlayerLogic.playingOn(ui),
                    style = TypeScale.body.style(FontWeight.SemiBold),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!ui.isConnected) CircularProgressIndicator(Modifier.size(ChipSpinner), color = Theme.text, strokeWidth = 2.dp)
            }
        }
        PlayerIconButton(R.drawable.ic_computer_fill, t("Где играть"), onDevices, tint = Theme.accent)
    }
}

/** Обложка трека ПК квадратом до 340; нет трека — карточка со значком ПК. */
@Composable
private fun RemoteCover(track: Track?, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val side: Dp = minOf(maxWidth, CoverMax)
        val shadow = Modifier.shadow(
            CoverShadow,
            RoundedCornerShape(CoverRadius),
            ambientColor = Color.Black.copy(COVER_SHADOW_ALPHA),
            spotColor = Color.Black.copy(COVER_SHADOW_ALPHA),
        )
        if (track != null) {
            CoverImage(track.coverUrl, side, CoverRadius, shadow)
        } else {
            Box(Modifier.size(side).then(shadow).background(Theme.card, RoundedCornerShape(CoverRadius)), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_computer), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(side / 5))
            }
        }
    }
}

@Composable
private fun RemoteTitle(track: Track?, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (track == null) {
            Text(t("На ПК ничего не играет"), style = TypeScale.sub.style(), color = Theme.textSecondary, textAlign = TextAlign.Center)
            return@Column
        }
        Text(
            track.title,
            style = TypeScale.h2.style(FontWeight.Bold),
            color = Theme.text,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            track.artist,
            style = TypeScale.body.style(),
            color = Theme.textSecondary,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Кнопки ПК живут только при связи: пока её нет — бледные и не нажимаются (накладка гасит тапы). */
private fun Modifier.dimmedUnless(enabled: Boolean): Modifier =
    graphicsLayer { alpha = if (enabled) 1f else OFF_ALPHA }.pointerInput(enabled) {
        if (!enabled) awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
    }

@Composable
private fun RemoteControls(ui: RemoteUiState, modifier: Modifier = Modifier) {
    val controller = RemoteGraph.controller
    val state = ui.state
    val playing = state?.playing == true
    val enabled = RemotePlayerLogic.controlsEnabled(ui)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = ControlsHeight)
            .dimmedUnless(enabled),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // повтор и перемешивание меняют на ПК — здесь только видно, что включено
        val repeatOn = state?.repeatMode?.let { it != RepeatMode.Off } == true
        StateIcon(
            if (state?.repeatMode == RepeatMode.One) R.drawable.ic_repeat_one else R.drawable.ic_repeat_all,
            repeatOn,
            RemotePlayerLogic.repeatLabel(repeatOn),
        )
        SkipButton(R.drawable.ic_prev_fill, t("Предыдущий трек")) { controller.send(RemoteCommand.Prev) }
        RemotePlayButton(playing) { controller.send(RemoteCommand.Toggle) }
        SkipButton(R.drawable.ic_next_fill, t("Следующий трек")) { controller.send(RemoteCommand.Next) }
        val shuffleOn = state?.shuffle == true
        StateIcon(R.drawable.ic_shuffle, shuffleOn, RemotePlayerLogic.shuffleLabel(shuffleOn))
    }
}

@Composable
private fun StateIcon(icon: Int, on: Boolean, description: String) {
    Box(Modifier.size(SkipSide - Sp.s3).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = if (on) Theme.accent else Theme.textTertiary,
            modifier = Modifier.size(StateIconSide),
        )
    }
}

@Composable
private fun SkipButton(icon: Int, description: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(SkipSide)
            .clip(CircleShape)
            .pressable(scale = 0.88f, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Theme.text, modifier = Modifier.size(SkipIcon))
    }
}

/** ⏯ — круг акцента 72, как на iPhone (у локального плеера он белый, у пульта — акцентный: сразу видно, что это ПК). */
@Composable
private fun RemotePlayButton(playing: Boolean, onClick: () -> Unit) {
    val description = if (playing) t("Пауза") else t("Играть")
    Box(
        Modifier
            .size(PlaySide)
            .pressable(scale = 0.92f, onClick = onClick)
            .semantics { contentDescription = description }
            .background(Theme.accent, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(if (playing) R.drawable.ic_pause_fill else R.drawable.ic_play_fill),
            contentDescription = null,
            tint = Theme.accentInk,
            modifier = Modifier.size(PlayIcon),
        )
    }
}

/** ♥ (если трек есть), значок громкости и ползунок: громкость ПК 0..1; палец отпущен — команда уходит. */
@Composable
private fun RemoteVolume(ui: RemoteUiState, modifier: Modifier = Modifier) {
    val controller = RemoteGraph.controller
    val state = ui.state
    var dragging by remember { mutableStateOf<Float?>(null) }
    val track = state?.track
    val liked = state?.liked == true
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = VolumeHeight)
            .dimmedUnless(RemotePlayerLogic.controlsEnabled(ui)),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (track != null) {
            val description = if (liked) t("Убрать из Любимых") else t("В Любимые")
            Box(
                Modifier
                    .size(SkipSide - Sp.s2)
                    .clip(CircleShape)
                    .pressable(scale = 0.85f) { controller.send(RemoteCommand.Like(track.ref, !liked)) }
                    .semantics { contentDescription = description },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(if (liked) R.drawable.ic_heart_fill else R.drawable.ic_heart),
                    contentDescription = null,
                    tint = if (liked) Theme.accent else Theme.text,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
        Icon(painterResource(R.drawable.ic_volume), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(20.dp))
        val description = t("Громкость на ПК")
        Slider(
            value = dragging ?: (state?.volume?.toFloat() ?: 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { controller.send(RemoteCommand.Volume(it.toDouble())) }
                dragging = null
            },
            valueRange = 0f..1f,
            colors = SliderDefaults.colors(
                thumbColor = Theme.text,
                activeTrackColor = Theme.text,
                inactiveTrackColor = Theme.text.copy(alpha = PLATE_ALPHA * 2),
            ),
            modifier = Modifier.weight(1f).semantics { contentDescription = description },
        )
    }
}

/** «Далее · список» и строки очереди ПК (тап — играть с неё); очередь пуста — кнопка «Sonar Mix на ПК». */
@Composable
private fun RemoteQueue(ui: RemoteUiState, modifier: Modifier = Modifier) {
    val controller = RemoteGraph.controller
    val state = ui.state
    val enabled = RemotePlayerLogic.controlsEnabled(ui)
    Column(modifier.fillMaxWidth().dimmedUnless(enabled), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        if (RemotePlayerLogic.showsWave(state)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = WaveHeight)
                    .clip(CircleShape)
                    .background(Theme.text.copy(alpha = PLATE_ALPHA), CircleShape)
                    .pressable { controller.send(RemoteCommand.PlayWave) },
                horizontalArrangement = Arrangement.spacedBy(Sp.s3 - 2.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_wave), contentDescription = null, tint = Theme.text, modifier = Modifier.size(22.dp))
                Text(t("Sonar Mix на ПК"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
            }
            return@Column
        }
        Text(
            RemotePlayerLogic.upNextTitle(state),
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = Theme.textSecondary,
            modifier = Modifier.padding(bottom = Sp.s1 + 2.dp),
        )
        state?.queue.orEmpty().forEachIndexed { index, track ->
            RemoteQueueRow(track) { controller.send(RemoteCommand.QueuePlayIndex(index)) }
        }
    }
}

@Composable
private fun RemoteQueueRow(track: Track, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().pressable(onClick = onClick).padding(vertical = Sp.s1 + 2.dp),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(track.coverUrl, QueueCoverSide, QueueCoverRadius)
        Column(Modifier.weight(1f)) {
            Text(track.title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(PlayerTime.format(track.durationMs.toLong()), style = TypeScale.meta.style(mono = true), color = Theme.textTertiary)
    }
}

/** Что показывает мини-плеер пульта: без позиции (она тикает отдельно, чтобы корень от неё не перерисовывался). */
private data class RemoteMini(val title: String, val playing: Boolean, val coverUrl: String?, val pcName: String)

private fun RemoteUiState.mini(): RemoteMini? {
    if (!isActive) return null
    return RemoteMini(
        title = state?.track?.title ?: t("На ПК ничего не играет"),
        playing = state?.playing == true,
        coverUrl = state?.track?.coverUrl,
        pcName = pcName,
    )
}

/**
 * Мини-плеер, когда играет ПК (`RemoteMiniPlayer` iPhone): обложка трека ПК, название и «Играет на {ПК}», пауза; нет активного
 * пульта — `null`. Позицию читает только полоска мини-плеера (часы тикают раз в секунду, пока пульт активен).
 */
@Composable
fun collectRemoteMiniState(): MiniPlayerState? {
    val ui = RemoteGraph.controller.ui
    val shell = remember { ui.map { it.mini() }.distinctUntilChanged() }.collectAsState(ui.value.mini())
    val latest = ui.collectAsState()
    val clock = remember { mutableLongStateOf(System.currentTimeMillis()) }
    val active = shell.value != null
    LaunchedEffect(active) {
        while (active) {
            clock.longValue = System.currentTimeMillis()
            delay(MINI_TICK_MS)
        }
    }
    val progress: () -> Float = remember(latest, clock) { { RemotePlayerLogic.fraction(latest.value, clock.longValue) } }
    val mini = shell.value ?: return null
    return MiniPlayerState(
        title = mini.title,
        artist = "",
        isPlaying = mini.playing,
        isLiked = false,
        progress = progress,
        coverUrl = mini.coverUrl,
        remoteName = mini.pcName,
    )
}

/** Тап по паузе мини-плеера пульта. */
fun remoteMiniToggle() {
    RemoteGraph.controller.send(RemoteCommand.Toggle)
}
