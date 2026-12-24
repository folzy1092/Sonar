package com.folzy.sonar.features.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.lyrics.LyricLine
import com.folzy.sonar.core.lyrics.Lyrics
import com.folzy.sonar.core.lyrics.LyricsClock
import com.folzy.sonar.core.lyrics.LyricsState
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.math.sin

// Текст песни на полном плеере — порт `LyricsView.swift` и блока `lyricsLayer` из `FullPlayerView.swift` iPhone
// (`ios/Sonar/Features/Player/`): крупные строки слева, текущая яркая и чуть крупнее, остальные тише и размыты по
// расстоянию; текущая — по словам (закраска), в паузах «• • •»; тап по строке — перемотка к ней; сама едет к 32 % высоты
// (плавно, если строка рядом), 3 с после ручной прокрутки не мешает; долгое нажатие — меню текста (`LyricsMenu.kt`).
// **Менять в обоих местах: iOS, Android** (числа и правила — `LyricsPaneLogic`). Вид — по умолчанию iPhone («Размытие»,
// «Обычная», по словам, размер L). Не перенесено: перевод, транслитерация, карточка со строками, затухание под шапкой.

private val LineSpacing = 26.dp
private val SideInset = 22.dp
private val PlainInset = 24.dp
private val DotDiameter = 15.dp
private val DotGap = 14.dp
private val DotsHeight = 28.dp
private val DotsStart = 4.dp
private val EmptyIcon = 34.dp
private val SpinnerSide = 28.dp
private const val LINE_ANIM_MS = 700
private const val FRAME_MIN_NANOS = 33_000_000L
private const val DOT_BASE_ALPHA = 0.3f
private const val DOT_FILL_ALPHA = 0.7f
private const val DOT_BASE_SCALE = 0.85f
private const val DOT_GROW = 0.25f
private const val DOT_BREATH = 0.12f
private const val BREATH_SPEED = 3.2
private const val BREATH_PHASE = 0.9
private const val BREATH_LIFT_DP = 3f
private const val DOT_COUNT = 3
private const val EMPTY_ICON_ALPHA = 0.6f
private const val EMPTY_TEXT_ALPHA = 0.75f

@Composable
fun LyricsPane(player: PlayerController, modifier: Modifier = Modifier) {
    val store = SonarApp.lyrics
    val scope = rememberCoroutineScope()
    val trackFlow = remember(player) { player.state.map { it.current }.distinctUntilChanged { a, b -> a?.ref == b?.ref } }
    val track by trackFlow.collectAsState(player.state.value.current)
    val state by store.state.collectAsState()
    val loadedRef by store.trackRef.collectAsState()
    var menuOpen by remember { mutableStateOf(false) }
    val current = track

    LaunchedEffect(current?.ref) { current?.let { store.load(it) } }

    // текст следующего трека — заранее, чтобы при переходе он уже был (как на iPhone)
    val nextFlow = remember(player) { player.state.map { it.upcoming.firstOrNull() }.distinctUntilChanged { a, b -> a?.ref == b?.ref } }
    val next by nextFlow.collectAsState(player.state.value.upcoming.firstOrNull())
    LaunchedEffect(next?.ref) { next?.let { store.preload(it) } }

    Box(modifier.fillMaxSize()) {
        if (current != null) {
            val shown = state
            when {
                loadedRef != current.ref || shown is LyricsState.Loading || shown is LyricsState.Idle -> Spinner()
                shown is LyricsState.Found -> LyricsList(shown.lyrics, current, player, onMenu = { menuOpen = true })
                else -> NotFound(onRetry = { scope.launch { store.reload(current) { player.state.value.current?.ref == current.ref } } }, onMenu = { menuOpen = true })
            }
        }
    }
    if (menuOpen && current != null) {
        LyricsMenuSheet(
            track = current,
            store = store,
            onReload = { scope.launch { store.reload(current) { player.state.value.current?.ref == current.ref } } },
            onDismiss = { menuOpen = false },
        )
    }
}

@Composable
private fun Spinner() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = Theme.text, strokeWidth = 2.dp, modifier = Modifier.size(SpinnerSide))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NotFound(onRetry: () -> Unit, onMenu: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Column(
        Modifier
            .fillMaxSize()
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onMenu()
                },
                onClick = {},
            ),
        verticalArrangement = Arrangement.spacedBy(Sp.s3, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(R.drawable.ic_lyrics), contentDescription = null, tint = Theme.text.copy(alpha = EMPTY_ICON_ALPHA), modifier = Modifier.size(EmptyIcon))
        Text(t("Текст не найден"), style = TypeScale.body.style(FontWeight.Medium).copy(fontSize = 17.sp), color = Theme.text.copy(alpha = EMPTY_TEXT_ALPHA))
        Text(
            text = t("Найти заново"),
            style = TypeScale.body.style(FontWeight.SemiBold).copy(fontSize = 15.sp),
            color = Theme.accent,
            modifier = Modifier.pressable(onClick = onRetry).padding(Sp.s2),
        )
    }
}

@Composable
private fun LyricsList(lyrics: Lyrics, track: Track, player: PlayerController, onMenu: () -> Unit) {
    val store = SonarApp.lyrics
    val offsets by store.offsets.collectAsState()
    val offset = LyricsClock.offsetFromMs(offsets[track.ref])
    val timeline = remember(track.ref) { LyricsTimeline() }
    val time = remember(track.ref) { mutableDoubleStateOf(0.0) }
    var playing by remember(track.ref) { mutableStateOf(player.state.value.isPlaying) }
    val manual = remember(track.ref) { ManualScrollGuard() }

    // часы текста догоняют позицию плеера (тик раз в 0,5 с); между тиками время идёт само
    LaunchedEffect(player, track.ref) {
        // скорость — слышимая: после сведения дек ещё несколько секунд на коэффициенте перехода, а не на выбранной
        combine(player.state, player.sound, player.heardRate) { state, sound, heard ->
            LyricsPlayerSnapshot(state.positionMs, state.durationMs, state.isPlaying, heard ?: sound.exactRate)
        }.distinctUntilChanged().collect { snapshot ->
            timeline.update(snapshot.positionMs, snapshot.durationMs, snapshot.playing, snapshot.rate)
            playing = snapshot.playing
            time.doubleValue = timeline.read()
        }
    }
    // кадры — только пока играет и приложение на экране
    FrameClock(playing) { time.doubleValue = timeline.read() }

    val active by remember(lyrics, offset) { derivedStateOf { LyricsPaneLogic.activeLine(lyrics, time.doubleValue, offset) } }
    val introSlot = lyrics.synced && LyricsClock.hasIntro(lyrics.lines)
    val listState = rememberLazyListState()

    val userScroll = remember(track.ref) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // листают сами — не дёргаем к текущей строке 3 с
                if (source == NestedScrollSource.UserInput) manual.touch(System.currentTimeMillis())
                return Offset.Zero
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().nestedScroll(userScroll)) {
        val topInset = if (lyrics.synced) maxHeight * LyricsPaneLogic.ANCHOR else PlainInset
        val bottom = if (lyrics.synced) maxHeight * (1f - LyricsPaneLogic.ANCHOR) else PlainInset
        FollowActiveLine(listState, lyrics, track.ref, introSlot, { active }) { manual.allowed(System.currentTimeMillis()) }
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = SideInset, end = SideInset, top = topInset, bottom = bottom),
            verticalArrangement = Arrangement.spacedBy(LineSpacing),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (introSlot) {
                item(key = "intro") {
                    Box(Modifier.fillMaxWidth().height(DotsHeight), contentAlignment = Alignment.CenterStart) {
                        if (active == null) GapDots(progress = { LyricsClock.gapProgress(lyrics.lines, time.doubleValue + offset) }, time = { time.doubleValue + offset })
                    }
                }
            }
            items(lyrics.lines, key = { it.id }) { line ->
                LyricLineRow(
                    line = line,
                    lyrics = lyrics,
                    delta = LyricsPaneLogic.delta(line.id, active, lyrics.synced),
                    time = { time.doubleValue + offset },
                    onTap = {
                        if (!lyrics.synced) return@LyricLineRow
                        // тап — «слушаю отсюда»: автопрокрутка снова включена
                        manual.release()
                        val target = LyricsPaneLogic.seekTargetMs(line, offset)
                        timeline.seek(target)
                        time.doubleValue = timeline.read()
                        player.seek(target)
                    },
                    onMenu = onMenu,
                )
            }
        }
    }
}

/** Едет к текущей строке: рядом — плавно, далеко (открыли на середине трека, перемотали) — сразу. */
@Composable
private fun FollowActiveLine(
    listState: LazyListState,
    lyrics: Lyrics,
    trackRef: String,
    introSlot: Boolean,
    active: () -> Int?,
    allowed: () -> Boolean,
) {
    LaunchedEffect(lyrics, trackRef) {
        var previous: Int? = null
        snapshotFlow(active).collect { line ->
            val from = previous
            previous = line
            if (line == null || !allowed()) return@collect
            val index = LyricsPaneLogic.listIndex(line, introSlot)
            val height = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: 0
            // точка строки на высоте 32 % встаёт на точку 32 % экрана: контентный отступ сверху уже равен 32 %
            val offset = (height * LyricsPaneLogic.ANCHOR).roundToInt()
            if (LyricsClock.scrollsSmoothly(from, line)) listState.animateScrollToItem(index, offset) else listState.scrollToItem(index, offset)
        }
    }
}

/** Кадры времени текста ~30 в секунду: только пока играет и приложение на экране (не жжём батарею в паузе и в фоне). */
@Composable
private fun FrameClock(playing: Boolean, onFrame: () -> Unit) {
    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        ProcessLifecycleOwner.get().lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var last = 0L
            while (true) {
                withFrameNanos { nanos ->
                    if (nanos - last >= FRAME_MIN_NANOS) {
                        last = nanos
                        onFrame()
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LyricLineRow(
    line: LyricLine,
    lyrics: Lyrics,
    delta: Int,
    time: () -> Double,
    onTap: () -> Unit,
    onMenu: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val look = LyricsPaneLogic.lineLook(delta, lyrics.synced)
    val alpha by animateFloatAsState(look.alpha, tween(LINE_ANIM_MS), label = "line-alpha")
    val scale by animateFloatAsState(look.scale, tween(LINE_ANIM_MS), label = "line-scale")
    val blur by animateFloatAsState(look.blur, tween(LINE_ANIM_MS), label = "line-blur")
    val isCurrent = delta == 0 && lyrics.synced
    Box(
        Modifier
            .fillMaxWidth()
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onMenu()
                },
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onTap()
                },
            )
            .graphicsLayer {
                this.alpha = alpha
                scaleX = scale
                scaleY = scale
                transformOrigin = TransformOrigin(0f, 0.5f)
            }
            .blur(blur.dp, BlurredEdgeTreatment.Unbounded),
    ) {
        when {
            line.isPause && lyrics.synced -> GapDots(
                progress = { if (isCurrent) LyricsClock.gapProgress(lyrics.lines, time()) else 0.0 },
                time = { if (isCurrent) time() else 0.0 },
            )
            line.isPause -> InstrumentalNote()
            isCurrent -> KaraokeText(line, lyrics.wordSynced, time)
            else -> LineText(line.text)
        }
    }
}

/** Non-synced empty lyric line: a vector note, with the original text line's metrics. */
@Composable
private fun InstrumentalNote() {
    val style = LocalTextStyle.current.merge(TypeScale.display.style(FontWeight.Bold)
        .copy(fontSize = LyricsPaneLogic.FONT_SP.sp))
    val measurer = rememberTextMeasurer()
    val lineHeight = with(LocalDensity.current) {
        measurer.measure(AnnotatedString(" "), style = style).size.height.toDp()
    }
    val noteSide = with(LocalDensity.current) { LyricsPaneLogic.FONT_SP.sp.toDp() * 0.75f }
    Box(Modifier.height(maxOf(lineHeight, noteSide)), contentAlignment = Alignment.CenterStart) {
        Icon(painterResource(R.drawable.ic_music), contentDescription = t("Проигрыш"),
            tint = Theme.text, modifier = Modifier.size(noteSide))
    }
}

@Composable
private fun LineText(text: String) {
    Text(text, style = TypeScale.display.style(FontWeight.Bold).copy(fontSize = LyricsPaneLogic.FONT_SP.sp), color = Theme.text)
}

/** Текущая строка по словам: спетые — яркие, ещё нет — приглушённые, текущее слово — между. */
@Composable
private fun KaraokeText(line: LyricLine, wordSynced: Boolean, time: () -> Double) {
    val base = Theme.text
    val text = buildAnnotatedString {
        for (word in LyricsPaneLogic.karaoke(line, time(), wordSynced)) {
            withStyle(SpanStyle(color = base.copy(alpha = word.alpha))) { append(word.text) }
        }
    }
    Text(text, style = TypeScale.display.style(FontWeight.Bold).copy(fontSize = LyricsPaneLogic.FONT_SP.sp))
}

/** Пауза между строками: три точки наливаются по очереди и чуть дышат. Состояние читается при рисовании — без перекомпоновки. */
@Composable
private fun GapDots(progress: () -> Double, time: () -> Double) {
    val color = Theme.text
    Canvas(Modifier.padding(start = DotsStart).size(DotDiameter * DOT_COUNT + DotGap * (DOT_COUNT - 1), DotsHeight)) {
        val p = progress()
        val t = time()
        val radius = DotDiameter.toPx() / 2
        for (i in 0 until DOT_COUNT) {
            val local = (p * DOT_COUNT - i).coerceIn(0.0, 1.0).toFloat()
            val breath = if (t > 0) sin(t * BREATH_SPEED - i * BREATH_PHASE).toFloat() else 0f
            val scale = DOT_BASE_SCALE + DOT_GROW * local + DOT_BREATH * breath
            val x = radius + i * (DotDiameter + DotGap).toPx()
            drawCircle(
                color = color.copy(alpha = DOT_BASE_ALPHA + DOT_FILL_ALPHA * local),
                radius = radius * scale,
                center = Offset(x, size.height / 2 - BREATH_LIFT_DP.dp.toPx() * breath),
            )
        }
    }
}
