package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.SectionTitle
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.SquareArtistCard
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.theme.Sp

// Страница исполнителя — порт `ArtistScreen` iPhone (`ios/Sonar/Features/Library/ArtistAlbumScreens.swift`): шапка с
// квадратным аватаром и строкой чисел, «Популярное» (5 строк), «Альбомы и синглы», «Похожие». Подписка, «Все треки»,
// репосты, «Прогулка по похожим» и «потянуть вниз» — позже; «Похожие» пока только от сервиса (своих связей из Любимых нет).

private const val POPULAR_ROWS = 5

@Composable
fun ArtistScreen(
    model: ArtistModel,
    ref: String,
    name: String,
    env: PageEnv,
    onOpenAlbum: (Album) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
) {
    val state by model.page.state.collectAsState()
    val similar by model.similar.collectAsState()
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)
    val loaded = (state as? PageState.Loaded)?.value
    val artist = loaded?.artist
    val title = artist?.name ?: name
    val fallback = Service.fromRef(ref)?.let { t(it.info.name) }.orEmpty()
    val stats = PageText.artistStats(artist, fallback, I18n.lang) { I18n.translate(it) }

    LazyColumn(
        state = listState,
        modifier = env.modifier,
        contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
    ) {
        item(key = "header") {
            PageHeader(
                cover = artist?.avatarUrl,
                avatar = true,
                title = title,
                subtitle = stats,
                tracks = loaded?.tracks.orEmpty(),
                onPlay = { list, index -> onPlay(list, index, title) },
                modifier = Modifier.padding(horizontal = PageGutter),
            )
        }
        when (val current = state) {
            PageState.Loading -> item(key = "loading") { ArtistSkeleton() }
            is PageState.Failed -> item(key = "failed") { PageFailure(current.message, Modifier.padding(horizontal = PageGutter)) }
            is PageState.Loaded -> loadedItems(current.value.tracks, current.value.albums, similar, title, onOpenAlbum, onOpenArtist, onPlay)
        }
    }
}

private fun LazyListScope.loadedItems(
    tracks: List<Track>,
    albums: List<Album>,
    similar: List<Artist>,
    title: String,
    onOpenAlbum: (Album) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onPlay: (List<Track>, Int, String) -> Unit,
) {
    if (tracks.isNotEmpty()) {
        item(key = "popular-title") { SectionTitle(t("Популярное"), Modifier.padding(horizontal = PageGutter)) }
        val shown = tracks.take(POPULAR_ROWS)
        items(shown.size, key = { "popular-${shown[it].ref}-$it" }) { index ->
            TrackRow(shown[index], onClick = { onPlay(tracks, index, title) }, modifier = Modifier.padding(horizontal = PageGutter))
        }
    }
    if (albums.isNotEmpty()) {
        item(key = "albums-title") { SectionTitle(t("Альбомы и синглы"), Modifier.padding(horizontal = PageGutter)) }
        item(key = "albums") { AlbumsShelf(albums, onOpenAlbum) }
    }
    if (similar.isNotEmpty()) {
        item(key = "similar-title") { SectionTitle(t("Похожие"), Modifier.padding(horizontal = PageGutter)) }
        item(key = "similar") { SimilarShelf(similar, onOpenArtist) }
    }
}

/** «Похожие»: квадратные аватары 132 с ником и числом подписчиков. */
@Composable
private fun SimilarShelf(list: List<Artist>, onOpen: (Artist) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = PageGutter),
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        itemsIndexed(list, key = { index, it -> "${it.ref}-$index" }) { _, other ->
            val caption = other.followers?.takeIf { it > 0 }?.let { PageText.followers(it, I18n.lang) { key -> I18n.translate(key) } }
            SquareArtistCard(other.name, other.avatarUrl, caption, onClick = { onOpen(other) })
        }
    }
}

/** Каркас под шапкой, пока страница грузится: строки «Популярного». */
@Composable
private fun ArtistSkeleton() {
    SkeletonHost(Modifier.padding(horizontal = PageGutter).padding(top = Sp.s5)) {
        TrackRowsSkeleton(rows = POPULAR_ROWS)
    }
}
