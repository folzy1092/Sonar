package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ArtistTrack
import com.folzy.sonar.ui.components.ChipPill
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.theme.LocalLibraryDensity
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale

// «Все треки» исполнителя — порт `ArtistTracksScreen` iPhone (IOS_COMPACT Э6, вкладка «Треки» ПК): до 1000 треков,
// сортировка популярные · новые · название · длительность. Своего маршрута нет: экран показывает `ArtistScreen`
// по локальному состоянию; ‹ в шапке навигации идёт через системную «назад» (`BackHandler` в `ArtistScreen`). Список — `LazyColumn`, строки рисуются по мере прокрутки.

private const val SKELETON_ROWS = 8

@Composable
fun ArtistTracksScreen(
    name: String,
    loader: PageLoader<List<ArtistTrack>>,
    playing: String?,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int) -> Unit,
) {
    val state by loader.state.collectAsState()
    var sort by rememberSaveable { mutableStateOf(ArtistTrackSort.Popular) }
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)
    val count = (state as? PageState.Loaded)?.value?.size
    // 1000 треков не сортируем в каждом кадре: пересчёт только при смене списка, сортировки или языка
    val list = remember(state, sort, I18n.lang) {
        (state as? PageState.Loaded)?.value
            ?.let { sort.apply(it, Locale.forLanguageTag(I18n.lang.code)).map(ArtistTrack::track) }
            .orEmpty()
    }

    LazyColumn(
        state = listState,
        modifier = env.modifier,
        contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
    ) {
        item(key = "header") {
            TracksHeader(name, count, sort, { sort = it }, Modifier.padding(horizontal = PageGutter))
        }
        when (val current = state) {
            PageState.Loading -> item(key = "loading") {
                SkeletonHost(Modifier.padding(horizontal = PageGutter).padding(top = Sp.s3)) { TrackRowsSkeleton(rows = SKELETON_ROWS) }
            }
            is PageState.Failed -> item(key = "failed") { PageFailure(current.message, Modifier.padding(horizontal = PageGutter)) }
            is PageState.Loaded -> {
                item(key = "gap") { Spacer(Modifier.height(Sp.s3)) }
                items(list.size, key = { list[it].ref }) { index ->
                    val prefContext = androidx.compose.ui.platform.LocalContext.current
                    TrackRow(
                        list[index],
                        onClick = { com.folzy.sonar.features.settings.MobilePlaybackRules.row(list, index, com.folzy.sonar.features.settings.followRows(prefContext), onPlay) },
                        playing = list[index].ref == playing,
                        libraryDensity = LocalLibraryDensity.current.choice,
                        modifier = Modifier.padding(horizontal = PageGutter),
                    )
                }
            }
        }
    }
}

@Composable
private fun TracksHeader(
    name: String,
    count: Int?,
    sort: ArtistTrackSort,
    onSort: (ArtistTrackSort) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Text(
            text = name,
            style = TypeScale.display.style(),
            color = Theme.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = Sp.s4),
        )
        Text(
            text = count?.let { t("Все треки · {n}", mapOf("n" to it.toString())) } ?: t("Все треки"),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            modifier = Modifier.padding(top = Sp.s1),
        )
        LazyRow(
            modifier = Modifier.padding(top = Sp.s4).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            items(ArtistTrackSort.entries.size, key = { ArtistTrackSort.entries[it].name }) { index ->
                val option = ArtistTrackSort.entries[index]
                ChipPill(t(option.label), selected = option == sort, onClick = { onSort(option) })
            }
        }
    }
}
