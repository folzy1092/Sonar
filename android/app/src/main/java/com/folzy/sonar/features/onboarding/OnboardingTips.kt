package com.folzy.sonar.features.onboarding

import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateRectAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.onboarding.OnboardingStore
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// Подсказки первого запуска на Android (docs/ONBOARDING.md §2 шаг 3) — порт `ios/Sonar/Features/Onboarding/OnboardingTips.swift`:
// поверх настоящего интерфейса затемнение с вырезом вокруг нужного элемента, рядом карточка «заголовок · текст · N из M ·
// Пропустить · Дальше». Смысл — как на ПК и iPhone, вид свой, под палец. Какие подсказки и в каком порядке — ядро
// (`OnboardingStore.pickTip` / `advanceTip`); подсказка на элемент, которого сейчас нет на экране, пропускается. Элемент
// находим по рамке: `Modifier.onboardingTip(id)` кладёт её в `TipFrames`, слой читает их оттуда. Элемента у id нет (на Android,
// как на iPhone, нет такого, как «sync») — подсказка просто не показывается. Ни одного видимого элемента дольше ~1,5 с — конец.
// Предложение «Показать, что где?» для старого аккаунта — `OnboardingOffer` (OnboardingFlow.kt); переход на Главную после
// «Показать» и «Показать подсказки снова» делает корень (`RootScreen`: шаг стал «подсказки» → Главная, к началу).
// Отличия от iPhone: системная «Назад» = «Дальше» (на iPhone закрытия жестом нет, а «Назад» на Android нельзя оставить
// без ответа: она вывела бы из приложения прямо из подсказки); «убрать анимации» (масштаб анимаций 0) — всё без движения;
// для TalkBack приложение под слоем скрывает сам корень (`clearAndSetSemantics`), на iPhone это `isModal`.

private val HolePadding = Sp.s2
private val CardGap = Sp.s3
private val CardMaxWidth = 360.dp
private val MaxRadius = 20.dp
private const val DIM_ALPHA = 0.62f
private const val BODY_LINE_HEIGHT = 22f
private const val HOLE_STIFFNESS = 220f
private const val HOLE_DAMPING = 0.84f

/**
 * Слой подсказок: читает рамки элементов, переводит их в координаты слоя и рисует то, что просит ядро.
 * @param chromeOffset на сколько выше края экрана начинается нижняя панель (карточка под вырезом её не закрывает).
 */
@Composable
fun OnboardingTips(store: OnboardingStore, chromeOffset: Dp, modifier: Modifier = Modifier) {
    val state by store.state.collectAsState()
    val seen = state.seenTips
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val screen = Rect(Offset.Zero, size.toSize())
    val topInset = WindowInsets.statusBars.getTop(density).toFloat()
    val chromeTop = screen.height - with(density) { chromeOffset.toPx() }
    val visible = TipLayout.visibleFrames(TipFrames.frames, origin, screen, topInset, chromeTop)

    // подсказка на экране: пока её элемент на месте, не прыгаем к другой
    var current by remember { mutableStateOf<String?>(null) }
    val shown = TipSelection.choose(current, seen, visible.keys)
    LaunchedEffect(shown) { current = shown }

    EndWhenNothingToShow(store, shown)

    val spot = shown?.let { id -> visible[id]?.let { Spot(id, it) } }
    Box(
        modifier
            .fillMaxSize()
            .onGloballyPositioned {
                origin = it.positionInWindow()
                size = it.size
            },
    ) {
        if (spot != null) SpotLayer(store, spot, seen, visible.keys, screen, topInset, chromeTop)
    }
}

/** Подсказывать нечего (элементов нет на экране): ждём, не вернётся ли элемент, и заканчиваем, а не висим молча. */
@Composable
private fun EndWhenNothingToShow(store: OnboardingStore, shown: String?) {
    val latestShown by rememberUpdatedState(shown)
    LaunchedEffect(shown == null) {
        if (shown != null) return@LaunchedEffect
        delay(TipTiming.NO_ANCHOR_GRACE_MS)
        if (latestShown == null && store.tipsOn) store.finish()
    }
}

/** Затемнение с вырезом под элементом подсказки и карточка рядом; вырез плавно едет, карточка сменяется кроссфейдом. */
@Composable
private fun SpotLayer(
    store: OnboardingStore,
    spot: Spot,
    seen: List<String>,
    visibleIds: Set<String>,
    screen: Rect,
    topInset: Float,
    chromeTop: Float,
) {
    val density = LocalDensity.current
    val animates = rememberAnimates()
    val latestVisible by rememberUpdatedState(visibleIds)
    val onNext = { store.advanceTip(spot.id) { it in latestVisible } }
    // «Назад» закрывает подсказку, как «Дальше»: на iPhone закрытия жестом нет, а выйти из приложения отсюда нельзя
    BackHandler(onBack = onNext)
    val holePadding = with(density) { HolePadding.toPx() }
    val animatedHole by animateRectAsState(
        TipLayout.hole(spot.rect, screen, holePadding),
        if (animates) spring(HOLE_DAMPING, HOLE_STIFFNESS) else snap(),
        label = "tip-hole",
    )
    Dim(animatedHole, with(density) { MaxRadius.toPx() })
    AnimatedContent(
        targetState = spot,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            if (animates) fadeIn(tween(TipTiming.FADE_MS)) togetherWith fadeOut(tween(TipTiming.FADE_MS))
            else EnterTransition.None togetherWith ExitTransition.None
        },
        contentKey = { it.id },
        label = "tip-card",
    ) { card ->
        val (n, total) = TipSelection.progress(seen, visibleIds)
        CardSlot(
            hole = TipLayout.hole(card.rect, screen, holePadding),
            screen = screen,
            topLimit = topInset + with(density) { CardGap.toPx() },
            bottomLimit = chromeTop,
        ) {
            TipCard(
                id = card.id,
                n = n,
                total = total,
                last = TipSelection.isLast(seen, visibleIds),
                onNext = onNext,
                onSkip = { com.folzy.sonar.SonarApp.starterArtists.skipAll(); store.finish() },
            )
        }
    }
}

/** Подсказка на экране: id и рамка её элемента в координатах слоя. */
private data class Spot(val id: String, val rect: Rect)

/** Анимировать ли: системный масштаб анимаций 0 («убрать анимации») — аналог «Уменьшить движение». */
@Composable
private fun rememberAnimates(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember(resolver) {
        TipTiming.animates(Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f))
    }
}

/**
 * Затемнение с вырезом: весь слой минус скруглённый прямоугольник (заливка even-odd) и акцентная рамка вокруг выреза.
 * Касания по затемнению ничего не делают: подсказку закрывают кнопки карточки. Для TalkBack слой невидим.
 */
@Composable
private fun Dim(hole: Rect, maxRadius: Float) {
    val accent = Theme.accent
    val ring = with(LocalDensity.current) { Line.strong.toPx() }
    Canvas(Modifier.fillMaxSize().swallowTouches().clearAndSetSemantics { }) {
        val radius = TipLayout.radius(hole, maxRadius)
        val path = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(Rect(Offset.Zero, size))
            addRoundRect(RoundRect(hole, CornerRadius(radius)))
        }
        drawPath(path, Color.Black.copy(alpha = DIM_ALPHA))
        drawRoundRect(accent, hole.topLeft, hole.size, CornerRadius(radius), style = Stroke(ring))
    }
}

private fun Modifier.swallowTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/** Ставит карточку над или под вырезом ([TipLayout.cardTop]) по центру слоя; ширина — [TipLayout.cardWidth]. */
@Composable
private fun CardSlot(hole: Rect, screen: Rect, topLimit: Float, bottomLimit: Float, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val gutter = with(density) { Sp.gutter.toPx() }
    val maxWidth = with(density) { CardMaxWidth.toPx() }
    val gap = with(density) { CardGap.toPx() }
    Layout(content = content, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
        val width = TipLayout.cardWidth(constraints.maxWidth.toFloat(), gutter, maxWidth).roundToInt()
        val card = measurables.first().measure(Constraints(minWidth = width, maxWidth = width))
        val top = TipLayout.cardTop(hole, screen, card.height.toFloat(), gap, topLimit, bottomLimit)
        layout(constraints.maxWidth, constraints.maxHeight) {
            card.place((constraints.maxWidth - card.width) / 2, top.roundToInt())
        }
    }
}

/** Карточка подсказки. Для TalkBack — первая в обходе, текст читается сам при появлении (`liveRegion`). */
@Composable
private fun TipCard(id: String, n: Int, total: Int, last: Boolean, onNext: () -> Unit, onSkip: () -> Unit) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    Column(
        Modifier
            .semantics {
                isTraversalGroup = true
                traversalIndex = TALKBACK_FIRST
            }
            .background(Theme.background, shape)
            .background(Theme.plate, shape)
            .border(Line.hair, Theme.line, shape)
            .padding(Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Column(
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(Sp.s1),
        ) {
            Text(t(OnboardingTipText.title(id)), style = TypeScale.sub.style(), color = Theme.text)
            Text(
                t(OnboardingTipText.text(id)),
                style = TypeScale.body.style().copy(lineHeight = BODY_LINE_HEIGHT.sp),
                color = Theme.textSecondary,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s1)) {
            Text(
                t("{n} из {total}", mapOf("n" to "$n", "total" to "$total")),
                style = TypeScale.meta.style(mono = true),
                color = Theme.textTertiary,
                modifier = Modifier.weight(1f),
            )
            TipButton(t("Пропустить"), filled = false, onClick = onSkip)
            TipButton(if (last) t("Готово") else t("Дальше"), filled = true, onClick = onNext)
        }
    }
}

/** Кнопка карточки: высота [Ctl.l]. `filled` — акцентная капсула, иначе текст. */
@Composable
private fun TipButton(title: String, filled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = Ctl.l)
            .pressable(scale = 0.95f, onClick = onClick)
            .background(if (filled) Theme.accent else Color.Transparent, CircleShape)
            .padding(horizontal = if (filled) Sp.s4 else Sp.s3),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            title,
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = if (filled) Theme.accentInk else Theme.textSecondary,
            maxLines = 1,
        )
    }
}

/** Индекс обхода TalkBack: меньше нуля — читается раньше остального. */
private const val TALKBACK_FIRST = -1f
