package com.folzy.sonar.features.stats

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.history.TrackStat
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.stats.CoverAccent
import com.folzy.sonar.core.stats.Rgb
import com.folzy.sonar.core.stats.RecapCard
import com.folzy.sonar.core.stats.RecapColors
import com.folzy.sonar.core.stats.RecapEngine
import com.folzy.sonar.core.stats.RecapRef
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.CoverLoader
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Итоги месяца или года на весь экран — порт `RecapView` iPhone (`ios/Sonar/Features/Stats/RecapView.swift`, как ПК
// `RecapViewer.svelte`): шапка (знак Sonar, «Итоги месяца» и период, закрыть), карточки листаются свайпом и стрелками внизу,
// точки показывают, где ты. Подсчёт — `RecapEngine` на `Dispatchers.Default`, цвета — из обложки первого трека топа.
// Музыка итогов (`RecapMusicSession`): стартует один раз, когда итоги собраны; кнопка звука рядом с крестиком; уход с
// экрана гасит её и возвращает прежнюю очередь. Не перенесено: «Поделиться» и «Скопировать» картинкой (нужен FileProvider
// в манифесте).

private const val TINT_MS = 600
private val RoundButton = 46.dp
private val RoundIcon = 20.dp
private val DotIdle = 6.dp
private val DotActive = 18.dp
private val DotGap = 5.dp
private const val BACKDROP_GLOW_ALPHA = 0.32f
private const val BACKDROP_GLOW_RADIUS_DP = 420
private const val DISABLED_ALPHA = 0.35f

private class RecapLoad(val loading: Boolean, val cards: List<RecapCard>, val accent: Rgb?, val top: List<TrackStat> = emptyList())

/** Итоги [ref]; [player] — общий плеер приложения (музыку итогов ведёт [RecapMusicSession]); [onBack] — закрыть (крестик и «назад» системы). */
@Composable
fun RecapScreen(ref: RecapRef, player: PlayerController, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val load by produceState(RecapLoad(loading = true, cards = emptyList(), accent = null), ref) {
        markSeen(context, ref.id)
        val log = SonarApp.playLog
        val recap = withContext(Dispatchers.Default) { RecapEngine.compute(log.rows, log.tracks, ref) }
        val cards = RecapEngine.cards(recap)
        value = RecapLoad(loading = false, cards = cards, accent = null, top = recap.topTracks)
        if (cards.isEmpty()) return@produceState
        value = RecapLoad(loading = false, cards = cards, accent = sampleAccent(context, RecapEngine.coverUrl(recap)), top = recap.topTracks)
    }
    var musicOn by remember { mutableStateOf(RecapMusicSession.isEnabled(context)) }
    // музыка стартует один раз, когда итоги собраны; листание её не перезапускает
    LaunchedEffect(load.loading, load.cards.isNotEmpty()) {
        if (!load.loading && load.cards.isNotEmpty()) RecapMusicSession.start(context, player, load.top)
    }
    DisposableEffect(player) {
        onDispose { RecapMusicSession.close() }
    }
    val palette = animatedPalette(RecapColors.from(load.accent))
    BackHandler(onBack = onBack)

    Box(modifier.fillMaxSize().recapBackdrop(palette)) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
            Header(ref, palette, musicOn, onBack, onMusic = { musicOn = RecapMusicSession.toggle(context, player, load.top) })
            when {
                load.loading -> Message(R.drawable.ic_chart_fill, t("Собираю итоги…"), palette, Modifier.weight(1f))
                load.cards.isEmpty() ->
                    Message(R.drawable.ic_headphone_fill, t("Мало данных за этот период — послушай ещё немного"), palette, Modifier.weight(1f))
                else -> Cards(load.cards, ref, palette, Modifier.weight(1f))
            }
        }
    }
}

// ---- Шапка ----

@Composable
private fun Header(ref: RecapRef, colors: RecapPalette, musicOn: Boolean, onBack: () -> Unit, onMusic: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.gutter).padding(top = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_logo_fill), contentDescription = null, tint = colors.ink, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                RecapText.kindTitle(ref),
                style = TypeScale.meta.style(FontWeight.ExtraBold),
                color = colors.ink.copy(alpha = 0.6f),
            )
            Text(RecapText.periodTitle(ref), style = TypeScale.sub.style(FontWeight.Bold).copy(fontSize = 17.sp), color = colors.ink)
        }
        RoundButton(
            if (musicOn) R.drawable.ic_volume else R.drawable.ic_volume_off,
            if (musicOn) t("Выключить музыку итогов") else t("Включить музыку итогов"),
            colors,
            onMusic,
        )
        RoundButton(R.drawable.ic_close, t("Закрыть"), colors, onBack)
    }
}

// ---- Карточки ----

@Composable
private fun Cards(cards: List<RecapCard>, ref: RecapRef, colors: RecapPalette, modifier: Modifier) {
    val pager = rememberPagerState { cards.size }
    val scope = rememberCoroutineScope()
    val step = { delta: Int ->
        val next = pager.currentPage + delta
        if (next in cards.indices) scope.launch { pager.animateScrollToPage(next) }
        Unit
    }
    Column(modifier) {
        HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth(), key = { cards[it].id }) { page ->
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Sp.gutter, vertical = 18.dp),
            ) {
                RecapCardView(cards[page], ref, colors)
            }
        }
        Footer(pager.currentPage, cards.size, colors, onPrev = { step(-1) }, onNext = { step(1) })
    }
}

@Composable
private fun Footer(index: Int, count: Int, colors: RecapPalette, onPrev: () -> Unit, onNext: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.gutter).padding(bottom = Sp.s3),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundButton(R.drawable.ic_arrow_left, t("Назад"), colors, onPrev, enabled = index > 0)
        Dots(index, count, colors, Modifier.weight(1f))
        RoundButton(R.drawable.ic_arrow_right, t("Дальше"), colors, onNext, enabled = index < count - 1)
    }
}

@Composable
private fun Dots(index: Int, count: Int, colors: RecapPalette, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(DotGap, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until count) {
            val width by animateDpAsState(if (i == index) DotActive else DotIdle, spring(dampingRatio = 0.7f, stiffness = 600f), label = "dot")
            Box(
                Modifier
                    .width(width)
                    .height(DotIdle)
                    .background(if (i == index) colors.accent else colors.ink.copy(alpha = 0.25f), CircleShape),
            )
        }
    }
}

@Composable
private fun Message(@DrawableRes icon: Int, text: String, colors: RecapPalette, modifier: Modifier) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 40.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = colors.accent, modifier = Modifier.size(34.dp))
        Text(
            text,
            style = TypeScale.body.style(FontWeight.SemiBold),
            color = colors.ink.copy(alpha = 0.8f),
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun RoundButton(@DrawableRes icon: Int, label: String, colors: RecapPalette, onClick: () -> Unit, enabled: Boolean = true) {
    Box(
        Modifier
            .size(RoundButton)
            .pressable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label }
            .background(colors.ink.copy(alpha = if (enabled) 0.12f else 0.12f * DISABLED_ALPHA), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = colors.ink.copy(alpha = if (enabled) 1f else DISABLED_ALPHA),
            modifier = Modifier.size(RoundIcon),
        )
    }
}

// ---- Цвета и фон ----

/** Фон итогов: градиент из цветов обложки и мягкое пятно акцента справа сверху. */
private fun Modifier.recapBackdrop(colors: RecapPalette): Modifier = drawBehind {
    drawRect(Brush.verticalGradient(listOf(colors.bg, colors.bg2)))
    drawRect(
        Brush.radialGradient(
            listOf(colors.accent.copy(alpha = BACKDROP_GLOW_ALPHA), Color.Transparent),
            center = Offset(size.width, 0f),
            radius = BACKDROP_GLOW_RADIUS_DP.dp.toPx(),
        ),
    )
}

/** Смена цветов под обложку — плавно (0,6 с, как `tintDuration` iPhone). */
@Composable
private fun animatedPalette(target: RecapColors): RecapPalette {
    val spec = tween<Color>(TINT_MS)
    fun Rgb.color() = Color(argb)
    return RecapPalette(
        bg = animateColorAsState(target.bg.color(), spec, label = "bg").value,
        bg2 = animateColorAsState(target.bg2.color(), spec, label = "bg2").value,
        accent = animateColorAsState(target.accent.color(), spec, label = "accent").value,
        accentInk = animateColorAsState(target.accentInk.color(), spec, label = "accentInk").value,
        ink = target.ink.color(),
    )
}

/** Акцент обложки: уменьшенная до 48×48 картинка → k-means. Не загрузилась — null, итоги остаются нейтральными. */
private suspend fun sampleAccent(context: Context, url: String?): Rgb? {
    if (url.isNullOrBlank()) return null
    return try {
        val request = ImageRequest.Builder(context).data(url).size(CoverAccent.SIDE).allowHardware(false).build()
        val result = CoverLoader.get(context).execute(request) as? SuccessResult ?: return null
        withContext(Dispatchers.Default) {
            val bitmap = result.image.toBitmap()
            val small = Bitmap.createScaledBitmap(bitmap, CoverAccent.SIDE, CoverAccent.SIDE, true)
            val pixels = IntArray(CoverAccent.SIDE * CoverAccent.SIDE)
            small.getPixels(pixels, 0, CoverAccent.SIDE, 0, 0, CoverAccent.SIDE, CoverAccent.SIDE)
            CoverAccent.pick(pixels)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
