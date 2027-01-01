package com.folzy.sonar.features.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.em
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.stateDescription
import com.folzy.sonar.playback.PlaybackCommands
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
import androidx.compose.ui.AbsoluteAlignment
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
import com.folzy.sonar.core.share.LyricCardLayout
import com.folzy.sonar.core.share.LyricCardSelection
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.features.library.LibrarySearchField
import com.folzy.sonar.playback.LyricsLoop
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PlayerController
import kotlinx.coroutines.flow.collectLatest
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
// (плавно, если строка рядом), после ручной прокрутки ждёт явного возврата; долгое нажатие — меню текста (`LyricsMenu.kt`).
// **Менять в обоих местах: iOS, Android** (числа и правила — `LyricsPaneLogic`). Вид — по умолчанию iPhone («Размытие»,
// «Обычная», по словам, размер L). Не перенесено: перевод, транслитерация, затухание под шапкой.

private val LineSpacing = 26.dp
private val SideInset = 22.dp
private val PlainInset = 24.dp
private val DotDiameter = 15.dp
private val DotGap = 14.dp
private val DotsHeight = 28.dp
private val DotsStart = 4.dp
private val EmptyIcon = 34.dp
private val SpinnerSide = 28.dp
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
    val playback by remember(player) {
        player.state.map { it.withoutPosition() }.distinctUntilChanged()
    }.collectAsState(player.state.value.withoutPosition())
    val state by store.state.collectAsState()
    val loadedRef by store.trackRef.collectAsState()
    var menuOpen by remember(playback.current?.ref, playback.timelineEpoch, playback.accountGeneration) { mutableStateOf(false) }
    val current = playback.current
    val observedOwner by SonarApp.account.ownerGeneration.collectAsState()
    val owner = observedOwner
    val epoch = playback.timelineEpoch
    val generation = playback.accountGeneration
    val found = (state as? LyricsState.Found)?.lyrics?.takeIf { loadedRef == current?.ref }
    // A different queue occurrence, account or lyric edition must never inherit picked indices.
    var picked by remember(current?.ref, epoch, generation, owner, found) {
        mutableStateOf<List<Int>?>(null)
    }
    var card by remember(current?.ref, epoch, generation, owner, found) { mutableStateOf<LyricCardRequest?>(null) }
    fun live(): Boolean {
        val now = player.state.value
        return current != null && now.current?.ref == current.ref &&
            now.timelineEpoch == epoch && LyricCardSelection.currentGeneration(
                generation, now.accountGeneration, PlaybackCommands.accountGeneration,
            ) && LyricCardSelection.currentOwner(owner, SonarApp.account.ownerGeneration.value, generation,
                PlaybackCommands.accountGeneration) && store.trackRef.value == current.ref &&
            (store.state.value as? LyricsState.Found)?.lyrics == found && found != null
    }
    fun chooseCard() {
        menuOpen = false
        if (live() && found?.lines?.any { it.text.isNotBlank() } == true) picked = emptyList()
    }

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
                shown is LyricsState.Found -> key(current.ref, playback.timelineEpoch, playback.accountGeneration, shown.lyrics) {
                    LyricsList(
                        shown.lyrics, current, player, playback, onMenu = { if (picked == null) menuOpen = true },
                        picked = picked, onCard = ::chooseCard, onCancelCard = { picked = null },
                        onPick = { index ->
                            if (live()) picked?.let { picked = LyricCardSelection.toggle(it, index, shown.lyrics.lines.map { line -> line.text }) }
                        },
                        onMakeCard = {
                            if (live()) {
                                val lines = LyricCardSelection.texts(picked.orEmpty(), shown.lyrics.lines.map { it.text })
                                if (lines.isNotEmpty()) {
                                    card = LyricCardRequest(lines, current, owner, generation, epoch, shown.lyrics)
                                    picked = null
                                }
                            }
                        },
                    )
                }
                else -> NotFound(onRetry = { scope.launch { store.reload(current) { player.state.value.current?.ref == current.ref } } }, onMenu = { menuOpen = true })
            }
        }
    }
    if (menuOpen && current != null) {
        LyricsMenuSheet(
            track = current,
            store = store,
            position = { player.state.value.positionMs / 1000.0 },
            onReload = { scope.launch { store.reload(current) { player.state.value.current?.ref == current.ref } } },
            onDismiss = { menuOpen = false },
            onCard = ::chooseCard,
        )
    }
    card?.let { request ->
        LyricCardSheet(request, valid = { request.current(player) }, onDismiss = { card = null })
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
internal fun LyricsList(
    lyrics: Lyrics, track: Track, player: PlayerController, playback: PlaybackState, onMenu: () -> Unit,
    picked: List<Int>? = null, onCard: (() -> Unit)? = null, onCancelCard: () -> Unit = {},
    onPick: (Int) -> Unit = {}, onMakeCard: () -> Unit = {},
) {
    val store = SonarApp.lyrics
    val appearance = lyricsAppearance()
    val motion = rememberPlayerMotionAllowed()
    val offsets by store.offsets.collectAsState()
    val offset = LyricsClock.offsetFromMs(offsets[track.ref])
    fun snapshot(state: PlaybackState, rate: Double): LyricsPlayerSnapshot {
        // При передаче уже играющей B или изменении скорости позиция в последнем тике может устареть.
        return state.lyricSample(rate) {
            if (state === player.state.value) PlaybackCommands.livePositionMs() else null
        }
    }
    // Внешний key различает и два соседних вхождения одного ref. До первого кадра нужны
    // и фактическая секунда деки, и начальный индекс списка — иначе на миг видна первая строка.
    val first = remember { snapshot(player.state.value, player.heardRate.value ?: player.sound.value.exactRate) }
    val timeline = remember { LyricsTimeline().apply { update(first) } }
    val time = remember { mutableDoubleStateOf(timeline.read()) }
    var playing by remember { mutableStateOf(first.playing) }
    var reading by remember { mutableStateOf(LyricsReading()) }
    var anchor by remember { mutableStateOf(0 to 0) }
    val scope = rememberCoroutineScope()
    val matches = remember(lyrics, reading.query) { reading.matches(lyrics) }
    val hit = matches.getOrNull(reading.hit)
    val candidate = remember(lyrics, reading.selection, playback.lyricsTarget, offset) {
        reading.selection?.loop(lyrics, playback.lyricsTarget, offset)
    }

    // часы текста догоняют позицию плеера (тик раз в 0,5 с); между тиками время идёт само
    LaunchedEffect(player, track.ref) {
        // скорость — слышимая: после сведения дек ещё несколько секунд на коэффициенте перехода, а не на выбранной
        combine(player.state, player.sound, player.heardRate) { state, sound, heard ->
            if (state === player.state.value && state.timelineEpoch == playback.timelineEpoch &&
                state.current?.ref == track.ref && state.accountGeneration == playback.accountGeneration) {
                snapshot(state, heard ?: sound.exactRate)
            } else null
        }.distinctUntilChanged().collect { update ->
            if (update == null) return@collect
            timeline.update(update)
            playing = update.playing
            time.doubleValue = timeline.read()
        }
    }
    // кадры — только пока играет и приложение на экране
    FrameClock(playing) { time.doubleValue = timeline.read() }

    val active by remember(lyrics, offset) { derivedStateOf { LyricsPaneLogic.activeLine(lyrics, time.doubleValue, offset) } }
    val introSlot = lyrics.synced && LyricsClock.hasIntro(lyrics.lines)
    val firstVisible = remember { LyricsPaneLogic.firstVisible(lyrics, time.doubleValue, offset) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = firstVisible)

    val userScroll = remember(track.ref) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (lyrics.synced && source == NestedScrollSource.UserInput && !reading.manual) reading = reading.copy(manual = true)
                return Offset.Zero
            }
        }
    }

    LaunchedEffect(reading.manual, listState.isScrollInProgress, reading.query, reading.selecting) {
        if (reading.manual && !listState.isScrollInProgress && reading.query == null && !reading.selecting) {
            kotlinx.coroutines.delay(3000)
            reading = reading.copy(manual = false)
        }
    }

    val resume: () -> Unit = {
        if (!lyrics.synced && reading.query != null) {
            scope.launch { listState.scrollToItem(anchor.first, anchor.second) }
        }
        reading = LyricsReading()
    }
    BackHandler(picked != null || reading.query != null || reading.selecting) {
        if (picked != null) onCancelCard() else resume()
    }
    LaunchedEffect(picked != null) {
        if (picked != null) reading = LyricsReading(manual = true)
    }
    LaunchedEffect(hit) {
        if (hit != null) listState.scrollToItem(LyricsPaneLogic.listIndex(hit, introSlot))
    }
    Column(Modifier.fillMaxSize()) {
        if (picked == null) ReadingTools(
            reading, matches.size, lyrics.synced, playback, candidate,
            update = { next ->
                if (reading.query == null && next.query != null) {
                    anchor = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                }
                reading = next
            },
            resume = resume,
            loop = { loop, enabled ->
                player.setLyricsLoop(loop, enabled)
                resume()
            },
            onCard = onCard,
            hasCardLines = lyrics.lines.any { it.text.isNotBlank() },
        )
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().nestedScroll(userScroll)) {
            val lineWidth = (maxWidth - SideInset * 2).value
            val font = appearance.font(lineWidth)
            // Увеличение активной строки не должно выходить за отступ даже в альбомной ориентации.
            val reserve = if (appearance.style == "shift") 14f else 0f
            val maxScale = 1f + (SideInset.value - reserve) / lineWidth.coerceAtLeast(1f)
            val topInset = if (lyrics.synced) maxHeight * LyricsPaneLogic.ANCHOR else PlainInset
            val bottom = if (lyrics.synced) maxHeight * (1f - LyricsPaneLogic.ANCHOR) else PlainInset
            if (picked == null && reading.following && lyrics.synced) FollowActiveLine(listState, lyrics, track.ref, introSlot, motion, font) { active }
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
                        font = font, maxScale = maxScale, appearance = appearance, motion = motion,
                        lyrics = lyrics,
                        delta = if (active?.let { LyricsPaneLogic.samePartTime(line, lyrics.lines[it]) } == true) 0
                            else LyricsPaneLogic.delta(line.id, active, lyrics.synced),
                        reading = picked != null || reading.query != null || reading.selecting,
                        highlighted = if (picked != null) line.id in picked
                            else hit == line.id || reading.selection?.range?.contains(line.id) == true,
                        cardPicking = picked != null,
                        time = { time.doubleValue + offset },
                        onTap = {
                            if (picked != null) {
                                if (line.text.isNotBlank()) onPick(line.id)
                                return@LyricLineRow
                            }
                            if (!lyrics.synced) return@LyricLineRow
                            if (reading.selecting) {
                                if (!line.isPause) reading = reading.choose(line.id)
                                return@LyricLineRow
                            }
                            resume()
                            val target = LyricsPaneLogic.seekTargetMs(line, offset)
                            timeline.seek(target)
                            time.doubleValue = timeline.read()
                            player.seekTimeline(target, track.ref, playback.pos, playback.context, playback.durationMs, playback.timelineEpoch)
                        },
                        onMenu = { if (picked == null) onMenu() },
                    )
                }
            }
        }
        if (picked != null) {
            Text(
                if (picked.isEmpty()) t("Выбери до четырёх строк, и получится картинка, как у Genius")
                else t("Выбрано {n} из {max}", mapOf("n" to picked.size.toString(), "max" to LyricCardLayout.maxLines.toString())),
                modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.s3),
                style = TypeScale.small.style(), color = Theme.textSecondary, textAlign = TextAlign.Center,
            )
            Row(Modifier.fillMaxWidth().padding(horizontal = Sp.s3), horizontalArrangement = Arrangement.Center) {
                DialogButton(t("Отмена"), onCancelCard)
                DialogButton(t("Сделать карточку"), onMakeCard, enabled = picked.isNotEmpty())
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
    motion: Boolean,
    font: Float,
    active: () -> Int?,
) {
    LaunchedEffect(lyrics, trackRef, motion, font) {
        var previous: Int? = null
        snapshotFlow(active).collectLatest { line ->
            val from = previous
            previous = line
            if (line == null) {
                listState.scrollToItem(0)
                return@collectLatest
            }
            val index = LyricsPaneLogic.listIndex(line, introSlot)
            val height = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: 0
            // точка строки на высоте 32 % встаёт на точку 32 % экрана: контентный отступ сверху уже равен 32 %
            val offset = (height * LyricsPaneLogic.ANCHOR).roundToInt()
            if (motion && LyricsClock.scrollsSmoothly(from, line)) listState.animateScrollToItem(index, offset) else listState.scrollToItem(index, offset)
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
    font: Float,
    maxScale: Float,
    appearance: LyricsAppearance,
    motion: Boolean,
    lyrics: Lyrics,
    delta: Int,
    reading: Boolean,
    highlighted: Boolean,
    cardPicking: Boolean = false,
    time: () -> Double,
    onTap: () -> Unit,
    onMenu: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val look = appearance.line(delta, lyrics.synced && !reading, motion)
    val transform = if (look.bounce) spring<Float>(dampingRatio = .62f, stiffness = 95f) else tween(look.duration)
    val alpha by animateFloatAsState(look.alpha, tween(look.duration), label = "line-alpha")
    val scale by animateFloatAsState(look.scale, transform, label = "line-scale")
    val blur by animateFloatAsState(look.blur, tween(look.duration), label = "line-blur")
    val dx by animateFloatAsState(look.dx, transform, label = "line-x")
    val dy by animateFloatAsState(look.dy, transform, label = "line-y")
    val rx by animateFloatAsState(look.rx, transform, label = "line-flip")
    val rz by animateFloatAsState(look.rz, transform, label = "line-tilt")
    val ladder = if (look.ladder) {
        val offset = remember { Animatable(0f) }
        var previous by remember { mutableStateOf(delta) }
        LaunchedEffect(delta) {
            val step = look.ladderStep(previous, delta)
            previous = delta
            if (step > 0) {
                offset.animateTo(5f * step, tween(110))
                offset.animateTo(0f, tween(260, delayMillis = 35 * step))
            } else offset.snapTo(0f)
        }
        offset
    } else null
    val isCurrent = delta == 0 && lyrics.synced && !reading
    val reply = LyricsPaneLogic.reply(line)
    val align = if (reply) TextAlign.Right else TextAlign.Left
    val activeLabel = if (isCurrent && !line.isPause) t("Сейчас играет") else null
    Box(
        Modifier
            .fillMaxWidth()
            .semantics {
                traversalIndex = line.id.toFloat()
                if (activeLabel != null) stateDescription = activeLabel
            }
            .then(if (highlighted) Modifier.background(Theme.accent.copy(alpha = 0.24f)).semantics { selected = true } else Modifier)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = !cardPicking || line.text.isNotBlank(),
                onLongClick = if (cardPicking) null else ({
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onMenu()
                }),
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onTap()
                },
            )
            .graphicsLayer {
                this.alpha = if (cardPicking) (if (highlighted) 1f else 0.6f) else alpha
                translationX = (if (reply) -dx else dx).dp.toPx()
                translationY = (dy + (ladder?.value ?: 0f)).dp.toPx()
                rotationX = rx
                rotationZ = rz
                cameraDistance = 800.dp.toPx()
                scaleX = minOf(scale, maxScale)
                scaleY = minOf(scale, maxScale)
                transformOrigin = TransformOrigin(if (reply) 1f else 0f, 0.5f)
            }
            .blur(blur.dp, BlurredEdgeTreatment.Unbounded),
        contentAlignment = if (reply) AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft,
    ) {
        when {
            line.isPause && lyrics.synced -> GapDots(
                progress = { if (isCurrent) LyricsClock.gapProgress(lyrics.lines, time()) else 0.0 },
                time = { if (isCurrent) time() else 0.0 },
            )
            line.isPause -> InstrumentalNote(font)
            isCurrent && appearance.byWord -> KaraokeText(line, lyrics.wordSynced, time, align, font, appearance.spacing)
            else -> LineText(line, align, font, appearance.spacing)
        }
    }
}

/** Non-synced empty lyric line: a vector note, with the original text line's metrics. */
@Composable
private fun InstrumentalNote(font: Float) {
    val style = LocalTextStyle.current.merge(TypeScale.display.style(FontWeight.Bold)
        .copy(fontSize = font.sp))
    val measurer = rememberTextMeasurer()
    val lineHeight = with(LocalDensity.current) {
        measurer.measure(AnnotatedString(" "), style = style).size.height.toDp()
    }
    val noteSide = with(LocalDensity.current) { font.sp.toDp() * 0.75f }
    Box(Modifier.height(maxOf(lineHeight, noteSide)), contentAlignment = Alignment.CenterStart) {
        Icon(painterResource(R.drawable.ic_music), contentDescription = t("Проигрыш"),
            tint = Theme.text, modifier = Modifier.size(noteSide))
    }
}

@Composable
internal fun lyricStyle(line: LyricLine, font: Float, spacing: Float = 0f) =
    TypeScale.display.style(if (line.isBackground) FontWeight.Medium else FontWeight.Bold).copy(
        fontSize = (font * if (line.isBackground) 0.84f else 1f).sp,
        letterSpacing = spacing.em, lineHeight = 1.2.em, textDirection = TextDirection.Content, lineBreak = LineBreak.Paragraph,
    )

@Composable
private fun LineText(line: LyricLine, align: TextAlign, font: Float, spacing: Float) {
    Text(line.text, style = lyricStyle(line, font, spacing), color = Theme.text, textAlign = align)
}

/** Текущая строка по словам: спетые — яркие, ещё нет — приглушённые, текущее слово — между. */
@Composable
private fun KaraokeText(line: LyricLine, wordSynced: Boolean, time: () -> Double, align: TextAlign, font: Float, spacing: Float) {
    val base = Theme.text
    val text = buildAnnotatedString {
        for (word in LyricsPaneLogic.karaoke(line, time(), wordSynced)) {
            withStyle(SpanStyle(color = base.copy(alpha = word.alpha))) { append(word.text) }
        }
    }
    Text(text, style = lyricStyle(line, font, spacing), textAlign = align)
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

@Composable
private fun ReadingTools(
    reading: LyricsReading, count: Int, synced: Boolean, playback: PlaybackState, candidate: LyricsLoop?,
    update: (LyricsReading) -> Unit, resume: () -> Unit, loop: (LyricsLoop, Boolean) -> Unit,
    onCard: (() -> Unit)?, hasCardLines: Boolean,
) {
    val back = t("Вернуться к чтению")
    val query = reading.query
    val current = playback.lyricsLoop
    if (query != null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Sp.s2), verticalAlignment = Alignment.CenterVertically) {
            LibrarySearchField(query, { update(reading.copy(query = it, hit = 0)) }, Modifier.weight(1f), t("Найти в тексте"))
            PlayerIconButton(R.drawable.ic_close, back, resume)
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.s2),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            query != null -> {
                if (query.isNotBlank()) {
                    Text(
                        if (count == 0) t("Не найдено") else "${reading.hit + 1} / $count",
                        Modifier.weight(1f).padding(start = Sp.s2), style = TypeScale.small.style(), color = Theme.text,
                    )
                    if (count > 1) {
                        PlayerIconButton(R.drawable.ic_arrow_up, t("Предыдущее совпадение"), { update(reading.move(-1, count)) })
                        PlayerIconButton(R.drawable.ic_arrow_down, t("Следующее совпадение"), { update(reading.move(1, count)) })
                    }
                }
            }
            reading.selecting -> {
                if (candidate == null) {
                    Text(
                        if (reading.selection == null) t("Выбери строку или границы фрагмента") else t("Фрагмент недоступен"),
                        Modifier.weight(1f).padding(start = Sp.s2), style = TypeScale.small.style(), color = Theme.text,
                    )
                } else {
                    ReadingAction(t("Повторять")) { loop(candidate, true) }
                }
                PlayerIconButton(R.drawable.ic_close, back, resume)
            }
            else -> {
                if (current != null) {
                    PlayerIconButton(R.drawable.ic_repeat_one_fill, t("Остановить повтор"), { loop(current, false) }, active = true)
                } else if (synced && playback.lyricsTarget != null) {
                    PlayerIconButton(R.drawable.ic_repeat_all, t("Повтор фрагмента"), { update(reading.copy(selecting = true)) })
                }
                if (hasCardLines && onCard != null) PlayerIconButton(R.drawable.ic_image_plus, t("Карточка со строками"), onCard)
                PlayerIconButton(R.drawable.ic_search, t("Найти в тексте"), { update(reading.copy(query = "")) })
            }
        }
    }
}

@Composable
private fun ReadingAction(label: String, action: () -> Unit) {
    Box(
        Modifier.heightIn(min = 48.dp).pressable(onClick = action).padding(horizontal = Sp.s2),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(label, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accent)
    }
}
