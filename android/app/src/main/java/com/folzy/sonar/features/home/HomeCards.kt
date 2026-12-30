package com.folzy.sonar.features.home

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.LibraryDensity
import com.folzy.sonar.ui.theme.LocalTypeGrid
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeGrid
import com.folzy.sonar.ui.theme.TypeScale

// Карточки Главной — порт `MosaicCard`, `MosaicPlaceholder`, `RecentPager` и `PageDots` из `HomeView.swift` iPhone.
// Релиз и подсказка уже есть в `ui/components` (`ReleaseCard`, `HintCard`) — те же размеры, здесь не дублируются.

/** Сторона мозаики подборки — та же, что у релиза (`MosaicCard.side`). */
internal val MosaicSide = ReleaseSide
private val MosaicRadius = 18.dp
private val PlaceholderLine1 = 90.dp
private val PlaceholderLine2 = 130.dp
private val RecentRowMinHeight = LibraryDensity.Normal.rowHeight
private val RecentRowGap = Sp.s1
private val DotHeight = 7.dp
private val DotWide = 22.dp
private val DotGap = 5.dp
private const val DOT_IDLE_ALPHA = 0.6f

/** Подборка: мозаика из четырёх обложек, название жирным, первые артисты. */
@Composable
fun MosaicCard(
    title: String,
    subtitle: String,
    tracks: List<Track>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    side: Dp = MosaicSide,
    covers: List<String>? = null,
) {
    val grid = LocalTypeGrid.current.enabled
    Column(
        modifier.width(side).pressable(scale = 0.96f, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PlaylistCollage(covers ?: Covers.collage(tracks), side, MosaicRadius, Modifier.padding(bottom = if (grid) Sp.s1 else Sp.s2))
        Text(
            text = title,
            style = if (grid) TypeScale.body.style(FontWeight.Bold) else TypeScale.sub.style(FontWeight.ExtraBold),
            color = Theme.text,
            maxLines = if (grid) 2 else 1,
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
fun MosaicPlaceholder(modifier: Modifier = Modifier, side: Dp = MosaicSide) {
    SkeletonHost(modifier) {
        Column(Modifier.width(side), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SkeletonBlock(Modifier.size(side), radius = MosaicRadius)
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
    val grid = LocalTypeGrid.current.enabled
    val rowHeight = if (grid) TypeGrid.rowMinHeight else RecentRowMinHeight
    val gap = if (grid) 0.dp else RecentRowGap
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
                    .heightIn(min = rowHeight * HomeLogic.RECENT_PAGE + gap * (HomeLogic.RECENT_PAGE - 1))
                    .padding(horizontal = Sp.gutter),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                list.forEachIndexed { row, track ->
                    TrackRow(
                        track = track,
                        dense = grid,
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
    val grid = LocalTypeGrid.current.enabled
    val base = if (onOpenAll != null) Modifier.pressable(onClick = onOpenAll).heightIn(min = if (grid) Ctl.l else 0.dp) else Modifier
    Row(base, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(
            text = label, style = if (grid) TypeGrid.section else TypeScale.sub.style(FontWeight.SemiBold),
            color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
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
