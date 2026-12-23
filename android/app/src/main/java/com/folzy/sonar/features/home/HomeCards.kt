package com.folzy.sonar.features.home

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.Covers
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.PlaylistCollage
import com.folzy.sonar.ui.components.ReleaseSide
import com.folzy.sonar.ui.components.SkeletonBlock
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Карточки Главной — порт `MosaicCard`, `MosaicPlaceholder`, `RecentPager` и `PageDots` из `HomeView.swift` iPhone.
// Релиз и подсказка уже есть в `ui/components` (`ReleaseCard`, `HintCard`) — те же размеры, здесь не дублируются.

/** Сторона мозаики подборки — та же, что у релиза (`MosaicCard.side`). */
private val MosaicSide = ReleaseSide
private val MosaicRadius = 18.dp
private val PlaceholderLine1 = 90.dp
private val PlaceholderLine2 = 130.dp
private val RecentRowMinHeight = 56.dp
private val RecentRowGap = Sp.s1
private val DotHeight = 7.dp
private val DotWide = 22.dp
private val DotGap = 5.dp
private const val DOT_IDLE_ALPHA = 0.6f

/**
 * Обложка станции. Заголовок и управление находятся до иллюстрации, а не под отдельным экраном точек.
 * Без жеста по всей карточке: play и настройка имеют свои действия, поле сохраняет только свой отклик.
 */
@Composable
internal fun WaveHeroSurface(
    active: Boolean,
    playing: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    BoxWithConstraints(
        modifier.fillMaxWidth().clip(shape).background(Theme.surface).border(Line.hair, Theme.border, shape),
    ) {
        // Ширина именно карточки в окне/сплите. На большом шрифте оставляем управлению всю строку.
        val wide = maxWidth >= 560.dp && LocalDensity.current.fontScale <= 1.3f
        val artWidth = if (wide) (maxWidth * 0.34f).coerceIn(168.dp, 280.dp) else maxWidth
        val artHeight = if (wide) 148.dp else (maxWidth * 0.30f).coerceIn(84.dp, 120.dp)
        Box(Modifier.fillMaxWidth().heightIn(min = if (wide) artHeight else 0.dp)) {
            Box(
                Modifier.align(if (wide) Alignment.CenterStart else Alignment.TopStart)
                    .fillMaxWidth()
                    .padding(
                        start = Sp.s4,
                        top = Sp.s4,
                        end = Sp.s4 + if (wide) artWidth else 0.dp,
                        bottom = if (wide) Sp.s4 else artHeight + Sp.s2,
                    ),
            ) { content() }
            // Тот же Canvas, маска логотипа и системное «убрать анимации»; ни второго поля, ни своего таймера.
            SonarField(
                active = active,
                playing = playing,
                color = Theme.accent,
                modifier = Modifier.align(if (wide) Alignment.CenterEnd else Alignment.BottomCenter)
                    .size(artWidth, artHeight).padding(horizontal = Sp.s2),
            )
        }
    }
}

/** Подборка: мозаика из четырёх обложек, название жирным, первые артисты. */
@Composable
fun MosaicCard(title: String, subtitle: String, tracks: List<Track>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.width(MosaicSide).pressable(scale = 0.96f, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PlaylistCollage(Covers.collage(tracks), MosaicSide, MosaicRadius, Modifier.padding(bottom = Sp.s2))
        Text(
            text = title,
            style = TypeScale.sub.style(FontWeight.ExtraBold),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Каркас подборки, пока считается: дышит, как остальные каркасы (`SkeletonHost` держит 100 мс без мигания). */
@Composable
fun MosaicPlaceholder(modifier: Modifier = Modifier) {
    SkeletonHost(modifier) {
        Column(Modifier.width(MosaicSide), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SkeletonBlock(Modifier.size(MosaicSide), radius = MosaicRadius)
            SkeletonBlock(Modifier.width(PlaceholderLine1).height(14.dp), radius = 7.dp)
            SkeletonBlock(Modifier.width(PlaceholderLine2).height(12.dp), radius = 6.dp)
        }
    }
}

/**
 * «Недавнее ›»: страницы по четыре трека, листаются вбок, справа точки страниц. Страница короче остальных не прыгает по
 * высоте: у каждой минимум — четыре строки.
 * @param onOpenAll открыть весь список; `null` — страницы «Недавнего» ещё нет, заголовок без ›.
 */
@Composable
fun RecentPager(
    tracks: List<Track>,
    currentRef: String?,
    onPlay: (tracks: List<Track>, index: Int) -> Unit,
    onOpenAll: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val pages = HomeLogic.recentPages(tracks)
    val pager = rememberPagerState { pages.size }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter), verticalAlignment = Alignment.CenterVertically) {
            RecentTitle(onOpenAll)
            Spacer(Modifier.weight(1f))
            if (pages.size > 1) PageDots(count = pages.size, current = pager.currentPage)
        }
        HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) { page ->
            val list = pages[page]
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = RecentRowMinHeight * HomeLogic.RECENT_PAGE + RecentRowGap * (HomeLogic.RECENT_PAGE - 1))
                    .padding(horizontal = Sp.gutter),
                verticalArrangement = Arrangement.spacedBy(RecentRowGap),
            ) {
                list.forEachIndexed { row, track ->
                    TrackRow(
                        track = track,
                        playing = track.ref == currentRef,
                        onClick = { onPlay(tracks, HomeLogic.recentIndex(page, row)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RecentTitle(onOpenAll: (() -> Unit)?) {
    val label = t("Недавнее")
    val base = if (onOpenAll != null) Modifier.pressable(onClick = onOpenAll) else Modifier
    Row(base, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(text = label, style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1)
        if (onOpenAll != null) {
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = Theme.textSecondary,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

/** Точки страниц: текущая — вытянутая капсула. */
@Composable
fun PageDots(count: Int, current: Int, modifier: Modifier = Modifier) {
    val idle = Theme.textTertiary.let { it.copy(alpha = it.alpha * DOT_IDLE_ALPHA) }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(DotGap), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { index ->
            val width by animateDpAsState(
                if (index == current) DotWide else DotHeight,
                spring(dampingRatio = 0.84f, stiffness = 220f),
                label = "dot",
            )
            Row(
                Modifier
                    .width(width)
                    .height(DotHeight)
                    .background(if (index == current) Theme.text else idle, CircleShape),
            ) {}
        }
    }
}

/** Отступы горизонтального ряда карточек: поле экрана по бокам, карточки через 16. */
val ShelfPadding = PaddingValues(horizontal = Sp.gutter)
val ShelfGap = Sp.s4
