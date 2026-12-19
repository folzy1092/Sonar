package com.folzy.sonar.features.player

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Части полного плеера — порт topBar / lyricsTopBar / titleBlock / нижнего ряда из ios/Sonar/Features/Player/FullPlayerView.swift,
// размеры IOS_COMPACT Э5 п.1, 2, 4, 5. Менять в обоих местах: размеры и состав.

private val IconBoxSide = 44.dp
private val ChipRadius = 16.dp
private val ChipPadding = 14.dp
private val ChipGap = 6.dp
private val ChipIcon = 15.dp
private val ChipChevron = 13.dp
private const val CHIP_CHEVRON_ALPHA = 0.7f
private const val PLATE_ALPHA = 0.1f
private val TitleBlockMinHeight = 76.dp
private val HeartSide = 40.dp
private val HeartIcon = 22.dp
private val LyricsBarHeight = 52.dp
private val LyricsCoverSide = 38.dp
private val LyricsCoverRadius = 9.dp
private const val TITLE_LINE_HEIGHT = 1.18f

/** Кнопка 44 с одним значком: ⌄ и ⋯ шапки, «Т» и «Звук» внизу. [active] — круг акцента под значком (текст открыт). */
@Composable
internal fun PlayerIconButton(
    @DrawableRes icon: Int,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconSide: Dp = 26.dp,
    active: Boolean = false,
    enabled: Boolean = true,
    tint: Color = Theme.text,
) {
    Box(
        modifier
            .size(IconBoxSide)
            .clip(CircleShape)
            .then(if (active) Modifier.background(Theme.accent, CircleShape) else Modifier)
            .pressable(scale = 0.88f, enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = if (active) Theme.accentInk else tint,
            modifier = Modifier.size(iconSide).alpha(if (enabled) 1f else 0.4f),
        )
    }
}

/** Шапка: ⌄ слева, чип «откуда играет» по центру (тап — очередь), ⋯ справа (меню трека). */
@Composable
internal fun PlayerTopBar(
    contextLabel: String,
    contextIcon: ContextIcon,
    hasTrack: Boolean,
    onClose: () -> Unit,
    onQueue: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        PlayerIconButton(R.drawable.ic_chevron_down, t("Свернуть"), onClose, iconSide = 28.dp)
        Box(Modifier.weight(1f).padding(horizontal = Sp.s2), contentAlignment = Alignment.Center) {
            ContextChip(contextLabel, contextIcon, onQueue)
        }
        PlayerIconButton(R.drawable.ic_more, t("Меню трека"), onMenu, enabled = hasTrack)
    }
}

/** Чип: значок источника + название + маленький ⌄. */
@Composable
private fun ContextChip(label: String, icon: ContextIcon, onClick: () -> Unit) {
    val shape = RoundedCornerShape(ChipRadius)
    Row(
        Modifier
            .height(Ctl.s)
            .clip(shape)
            .background(Theme.text.copy(alpha = PLATE_ALPHA), shape)
            .pressable(onClick = onClick)
            .padding(horizontal = ChipPadding),
        horizontalArrangement = Arrangement.spacedBy(ChipGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(contextIconRes(icon)), contentDescription = null, tint = Theme.text, modifier = Modifier.size(ChipIcon))
        Text(
            text = label,
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(
            painterResource(R.drawable.ic_chevron_down),
            contentDescription = null,
            tint = Theme.text.copy(alpha = CHIP_CHEVRON_ALPHA),
            modifier = Modifier.size(ChipChevron),
        )
    }
}

@DrawableRes
private fun contextIconRes(icon: ContextIcon): Int = when (icon) {
    ContextIcon.Wave -> R.drawable.ic_wave_fill
    ContextIcon.Heart -> R.drawable.ic_heart_fill
    ContextIcon.Queue -> R.drawable.ic_queue_fill
}

/** Шапка при открытом тексте: ⌄ · капсула с треком (тап — обратно к обложке) · ⋯. */
@Composable
internal fun PlayerLyricsTopBar(
    track: Track?,
    onClose: () -> Unit,
    onBackToCover: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(LyricsBarHeight / 2)
    val back = t("Вернуться к обложке")
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        PlayerIconButton(R.drawable.ic_chevron_down, t("Свернуть"), onClose, iconSide = 28.dp)
        Spacer(Modifier.width(Sp.s2))
        Row(
            Modifier
                .weight(1f)
                .height(LyricsBarHeight)
                .clip(shape)
                .background(Theme.text.copy(alpha = PLATE_ALPHA), shape)
                .pressable(onClick = onBackToCover)
                .semantics { contentDescription = back }
                .padding(start = 6.dp, end = Sp.s3),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(track?.coverUrl, LyricsCoverSide, LyricsCoverRadius)
            Column(Modifier.weight(1f)) {
                Text(
                    text = track?.title.orEmpty(),
                    style = TypeScale.body.style(FontWeight.SemiBold),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track?.artist.orEmpty(),
                    style = TypeScale.meta.style().copy(fontSize = 13.sp),
                    color = Theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(Sp.s2))
        PlayerIconButton(R.drawable.ic_more, t("Меню трека"), onMenu, enabled = track != null)
    }
}

/** Название 22 bold до двух строк (не влезло — 18, потом многоточие), артист 16 под ним, справа ♥ 40. */
@Composable
internal fun PlayerTitleBlock(track: Track, liked: Boolean, onToggleLike: () -> Unit, modifier: Modifier = Modifier) {
    var titleSp by remember(track.ref, track.title) { mutableFloatStateOf(TitleFit.MAX_SP) }
    Row(
        modifier.fillMaxWidth().heightIn(min = TitleBlockMinHeight),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = TypeScale.h2.style(FontWeight.Bold).copy(fontSize = titleSp.sp, lineHeight = (titleSp * TITLE_LINE_HEIGHT).sp),
                color = Theme.text,
                maxLines = TitleFit.MAX_LINES,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout -> if (layout.hasVisualOverflow) titleSp = TitleFit.next(titleSp, overflow = true) },
            )
            Text(
                text = track.artist,
                style = TypeScale.body.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        val description = if (liked) t("Убрать из Любимых") else t("В Любимые")
        Box(
            Modifier
                .size(HeartSide)
                .clip(CircleShape)
                .background(Theme.text.copy(alpha = PLATE_ALPHA), CircleShape)
                .pressable(scale = 0.88f, onClick = onToggleLike)
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(if (liked) R.drawable.ic_heart_fill else R.drawable.ic_heart),
                contentDescription = null,
                tint = if (liked) Theme.accent else Theme.text,
                modifier = Modifier.size(HeartIcon),
            )
        }
    }
}

/**
 * «Далее · название» одной строкой под кнопками; тап — очередь. Без следующего трека ([next] == null) место остаётся
 * пустым той же высоты, чтобы экран не прыгал.
 */
@Composable
internal fun PlayerUpNext(next: Track?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val spacing = modifier.fillMaxWidth().padding(top = Sp.s2, bottom = Sp.s3)
    if (next == null) {
        Text(text = "\u00A0", style = TypeScale.meta.style(), maxLines = 1, modifier = spacing)
        return
    }
    Text(
        text = "${t("Далее")} · ${next.title}",
        style = TypeScale.meta.style(),
        color = Theme.textTertiary,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = spacing.pressable(scale = 0.98f, role = null, onClick = onClick),
    )
}

/** Текст, общая панель EQ / сведения и отдельно прежние скорость, тон и таймер. */
@Composable
internal fun PlayerBottomRow(
    lyricsOpen: Boolean,
    blendOn: Boolean,
    ratingWaiting: Boolean,
    rate: Double,
    onLyrics: () -> Unit,
    onSound: () -> Unit,
    onSpeed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        PlayerIconButton(R.drawable.ic_letter_t, t("Текст песни"), onLyrics, iconSide = 22.dp, active = lyricsOpen, tint = Theme.textSecondary)
        Box {
            PlayerIconButton(
                R.drawable.ic_equalizer, t("Звук"), onSound, iconSide = 22.dp,
                tint = if (blendOn) Theme.accent else Theme.textSecondary,
            )
            if (ratingWaiting) {
                Box(Modifier.align(Alignment.TopEnd).padding(RatingDotInset).size(RatingDotSide).background(Theme.accent, CircleShape))
            }
        }
        val rateText = SoundSheetLogic.rateLabel(rate).replace(".0×", "×")
        val speedDescription = "${t("Скорость")}, $rateText"
        Box(
            Modifier.widthIn(min = IconBoxSide).heightIn(min = IconBoxSide)
                .clip(CircleShape).pressable(scale = 0.88f, onClick = onSpeed)
                .semantics { contentDescription = speedDescription }.padding(horizontal = Sp.s1),
            contentAlignment = Alignment.Center,
        ) {
            Text(rateText, style = TypeScale.body.style(FontWeight.SemiBold, mono = true), color = Theme.textSecondary)
        }
    }
}

private val RatingDotSide = 7.dp
private val RatingDotInset = 9.dp
