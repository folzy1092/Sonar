package com.folzy.sonar.features.stats

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.folzy.sonar.R
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.stats.Rgb
import com.folzy.sonar.core.stats.RecapCard
import com.folzy.sonar.core.stats.RecapRef
import com.folzy.sonar.core.stats.RecapServiceShare
import com.folzy.sonar.ui.components.CoverLoader
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.TypeScale
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

// Одна карточка итогов — порт `ios/Sonar/Features/Stats/RecapCardView.swift`. Числа бегут (`CountUpText`), строки появляются
// каскадом. Цвета — из обложки первого трека топа (`RecapPalette`), тема приложения здесь не участвует: итоги всегда тёмные,
// как `.preferredColorScheme(.dark)` на iPhone. Картинки для «Поделиться» — не перенесены (см. `RecapScreen.kt`).

/** Цвета итогов уже как `Color` — меняются плавно, когда подгрузилась обложка. */
data class RecapPalette(val bg: Color, val bg2: Color, val accent: Color, val accentInk: Color, val ink: Color)

private val CardRadius = 30.dp
private val CardPadding = 24.dp
private val BadgeSize = 60.dp
private val BadgeIcon = 28.dp
private val RowArt = 44.dp
private val HourChartHeight = 84.dp
private val HourBarMin = 4.dp
private val HourBarGap = 3.dp
private val ServiceBarHeight = 12.dp
private val ServiceBarMin = 6.dp
private val ServiceDot = 10.dp
private val NewArtistArt = 112.dp
private val RepeatArt = 132.dp
private const val CASCADE_STEP_MS = 70L
private const val CASCADE_MS = 380
private const val CASCADE_RISE_DP = 12
private const val COUNT_UP_MS = 900
private const val CARD_FILL_ALPHA = 0.07f
private const val CARD_BORDER_ALPHA = 0.12f
private const val PERCENT = 100f
private val HourLabels = listOf(0, 6, 12, 18)

private fun font(size: Float, weight: FontWeight, mono: Boolean = false): TextStyle =
    TypeScale.body.style(weight, mono).copy(fontSize = size.sp)

@Composable
fun RecapCardView(card: RecapCard, ref: RecapRef, colors: RecapPalette, modifier: Modifier = Modifier) {
    val text = RecapText.card(card, ref)
    val ink = colors.ink
    val shape = RoundedCornerShape(CardRadius)
    Column(
        modifier
            .fillMaxWidth()
            .background(ink.copy(alpha = CARD_FILL_ALPHA), shape)
            .border(1.dp, ink.copy(alpha = CARD_BORDER_ALPHA), shape)
            .padding(CardPadding),
    ) {
        Box(Modifier.appear(0)) { CardVisual(card, colors) }
        Text(
            text.eyebrow,
            style = font(14f, FontWeight.SemiBold),
            color = colors.accent,
            modifier = Modifier.padding(top = 18.dp).appear(1),
        )
        if (text.title.isNotEmpty()) {
            Text(
                text.title,
                style = font(30f, FontWeight.ExtraBold),
                color = ink,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp).appear(2),
            )
        }
        text.value?.let { value ->
            Row(Modifier.padding(top = Sp.s1).appear(3), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                CountUpText(value, font(64f, FontWeight.ExtraBold, mono = true), ink)
                Text(
                    text.unit,
                    style = font(20f, FontWeight.SemiBold),
                    color = ink.copy(alpha = 0.72f),
                    maxLines = 1,
                    modifier = Modifier.padding(bottom = Sp.s2),
                )
            }
        }
        text.lines.forEachIndexed { index, line ->
            Text(
                line,
                style = font(16f, FontWeight.Medium),
                color = ink.copy(alpha = 0.74f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp).appear(4 + index),
            )
        }
        Box(Modifier.padding(top = 18.dp).appear(6)) { CardDetail(card, colors) }
    }
}

// ---- Верх карточки ----

@Composable
private fun CardVisual(card: RecapCard, colors: RecapPalette) {
    when (card) {
        RecapCard.Intro -> Badge(R.drawable.ic_chart_fill, colors)
        is RecapCard.Minutes -> Badge(R.drawable.ic_headphone_fill, colors)
        is RecapCard.Tracks -> Badge(R.drawable.ic_music_fill, colors)
        is RecapCard.Artists -> Badge(R.drawable.ic_trophy_fill, colors)
        is RecapCard.NewArtist -> RecapArt(card.artist.avatarUrl, NewArtistArt, circle = true, ink = colors.ink)
        is RecapCard.Hour -> Badge(R.drawable.ic_clock_fill, colors)
        is RecapCard.Day -> Badge(R.drawable.ic_calendar_fill, colors)
        is RecapCard.OnRepeat -> RecapArt(card.track.track.coverUrl, RepeatArt, circle = false, ink = colors.ink)
        is RecapCard.Services -> Badge(R.drawable.ic_pie_fill, colors)
    }
}

@Composable
private fun Badge(@DrawableRes icon: Int, colors: RecapPalette) {
    Box(Modifier.size(BadgeSize).background(colors.accent, CircleShape), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), contentDescription = null, tint = colors.accentInk, modifier = Modifier.size(BadgeIcon))
    }
}

// ---- Списки и столбики ----

@Composable
private fun CardDetail(card: RecapCard, colors: RecapPalette) {
    when (card) {
        is RecapCard.Tracks -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            card.list.forEachIndexed { index, item ->
                RankRow(
                    rank = index + 1,
                    url = item.track.coverUrl,
                    circle = false,
                    title = item.track.title,
                    subtitle = item.track.artist,
                    trailing = RecapText.number(item.plays),
                    colors = colors,
                )
            }
        }
        is RecapCard.Artists -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            card.list.forEachIndexed { index, artist ->
                RankRow(
                    rank = index + 1,
                    url = artist.avatarUrl,
                    circle = true,
                    title = artist.name,
                    subtitle = RecapText.duration(artist.ms),
                    trailing = null,
                    colors = colors,
                )
            }
        }
        is RecapCard.Hour -> HourChart(card.hour, card.hours, colors)
        is RecapCard.Services -> ServicesBlock(card.list, colors)
        else -> Unit
    }
}

@Composable
private fun RankRow(rank: Int, url: String?, circle: Boolean, title: String, subtitle: String, trailing: String?, colors: RecapPalette) {
    val ink = colors.ink
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Text(
            rank.toString(),
            style = font(15f, FontWeight.ExtraBold, mono = true),
            color = if (rank == 1) colors.accent else ink.copy(alpha = 0.55f),
            modifier = Modifier.width(18.dp),
        )
        RecapArt(url, RowArt, circle, ink)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = font(15f, FontWeight.SemiBold), color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = font(13f, FontWeight.Normal), color = ink.copy(alpha = 0.62f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) {
            Text(trailing, style = font(14f, FontWeight.SemiBold, mono = true), color = ink.copy(alpha = 0.62f))
        }
    }
}

@Composable
private fun HourChart(peak: Int, hours: List<Long>, colors: RecapPalette) {
    val ink = colors.ink
    val top = max(1L, hours.maxOrNull() ?: 1L).toFloat()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth().height(HourChartHeight),
            horizontalArrangement = Arrangement.spacedBy(HourBarGap),
            verticalAlignment = Alignment.Bottom,
        ) {
            for (hour in 0 until minOf(24, hours.size)) {
                val height = max(HourBarMin.value, HourChartHeight.value * hours[hour] / top).dp
                val fill = when {
                    hour == peak -> colors.accent
                    hours[hour] > 0 -> ink.copy(alpha = 0.3f)
                    else -> ink.copy(alpha = 0.1f)
                }
                Box(Modifier.weight(1f).height(height).background(fill, CircleShape))
            }
        }
        Row(Modifier.fillMaxWidth()) {
            for (hour in HourLabels) {
                Text(
                    "%02d".format(hour),
                    style = font(11f, FontWeight.Medium, mono = true),
                    color = ink.copy(alpha = 0.5f),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ServicesBlock(list: List<RecapServiceShare>, colors: RecapPalette) {
    val ink = colors.ink
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(ServiceBarHeight)) {
            val gaps = HourBarGap * (list.size - 1)
            val room = (maxWidth - gaps).value
            Row(horizontalArrangement = Arrangement.spacedBy(HourBarGap)) {
                for (share in list) {
                    val width = max(ServiceBarMin.value, room * share.pct / PERCENT).dp
                    Box(Modifier.width(width).height(ServiceBarHeight).background(serviceColor(share.service, colors), CircleShape))
                }
            }
        }
        for (share in list) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(ServiceDot).background(serviceColor(share.service, colors), CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(RecapText.serviceTitle(share.service), style = font(15f, FontWeight.SemiBold), color = ink, modifier = Modifier.weight(1f))
                Text("${share.pct}%", style = font(15f, FontWeight.SemiBold, mono = true), color = ink.copy(alpha = 0.7f))
            }
        }
    }
}

private fun serviceColor(id: ServiceID, colors: RecapPalette): Color =
    Rgb.fromHex(ServiceRegistry.info(id).color)?.let { Color(it.argb) } ?: colors.accent

// ---- Мелочи ----

/** Число набегает от нуля за ~0,9 с (`CountUpText` iPhone). */
@Composable
private fun CountUpText(value: Int, style: TextStyle, color: Color) {
    val shown = remember(value) { Animatable(0f) }
    LaunchedEffect(value) { shown.animateTo(value.toFloat(), tween(COUNT_UP_MS, easing = FastOutSlowInEasing)) }
    Text(RecapText.number(shown.value.roundToInt()), style = style, color = color, maxLines = 1)
}

/** Обложка или аватар по ссылке; нет картинки — нота. */
@Composable
private fun RecapArt(url: String?, size: Dp, circle: Boolean, ink: Color) {
    val context = LocalContext.current
    val shape: Shape = if (circle) CircleShape else RoundedCornerShape(size * 0.18f)
    Box(Modifier.size(size).clip(shape).background(ink.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
        Icon(painterResource(R.drawable.ic_music), contentDescription = null, tint = ink.copy(alpha = 0.5f), modifier = Modifier.size(size * 0.4f))
        if (!url.isNullOrBlank()) {
            val request = remember(url) { ImageRequest.Builder(context).data(url).build() }
            AsyncImage(
                model = request,
                contentDescription = null,
                imageLoader = CoverLoader.get(context),
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(size),
            )
        }
    }
}

/** Появление строки каскадом: прозрачность и подъём на 12 dp, шаг 70 мс (`cascade` iPhone). */
@Composable
private fun Modifier.appear(index: Int): Modifier {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(index * CASCADE_STEP_MS)
        progress.animateTo(1f, tween(CASCADE_MS, easing = FastOutSlowInEasing))
    }
    return graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * CASCADE_RISE_DP.dp.toPx()
    }
}
