package com.folzy.sonar.features.library

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ArtistAlbums
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ArtistTrack
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.ui.components.SectionTitle
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.theme.LocalLibraryDensity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

// Страница исполнителя — порт `ArtistScreen` iPhone после IOS_COMPACT Э6 (`ios/Sonar/Features/Library/ArtistAlbumScreens.swift`):
// шапка с квадратным аватаром, строкой чисел и подпиской; «Популярное» — 5 строк и «Все треки · N ›»; «Альбомы и синглы»
// (у Spotify, где известен вид релиза, — «Альбомы» и «Синглы и EP» отдельно, без дублей, как на ПК; заголовок при пустых синглах — свой («Альбомы и синглы»));
// «Репосты» — 3 строки и «Все»; «Похожие» — аватары с подписчиками. Пустой раздел — без заголовка. «Все треки» открываются
// здесь же, без своего маршрута (локальное состояние + системная «назад»), см. `ArtistTracksScreen.kt`.
// Позже: «Прогулка по похожим», «потянуть вниз», страница из Любимых, когда сервис не отвечает.

private const val POPULAR_ROWS = 5

private fun PageState<List<ArtistTrack>>.loadedSize(): Int? = (this as? PageState.Loaded)?.value?.size

/**
 * @param currentRef ref играющего трека — название акцентом; по умолчанию никто не играет.
 */
@Composable
fun ArtistScreen(
    model: ArtistModel,
    ref: String,
    name: String,
    env: PageEnv,
    onOpenAlbum: (Album) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    currentRef: Flow<String?> = flowOf(null),
    library: LibraryStore = SonarApp.library,
    playlists: PlaylistStore = SonarApp.playlists,
) {
    var showAllTracks by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = showAllTracks && env.active) { showAllTracks = false }
    val allTracks = model.allTracks
    val playing by currentRef.collectAsState(initial = null)
    if (showAllTracks && allTracks != null) {
        val title = (model.page.state.collectAsState().value as? PageState.Loaded)?.value?.artist?.name ?: name
        ArtistTracksScreen(title, allTracks, playing, env) { list, index -> onPlay(list, index, title) }
    } else {
        ArtistPageContent(model, ref, name, env, playing, library, playlists, onOpenAlbum, onOpenArtist, onPlay) { showAllTracks = true }
    }
}

@Composable
private fun ArtistPageContent(
    model: ArtistModel,
    ref: String,
    name: String,
    env: PageEnv,
    playing: String?,
    library: LibraryStore,
    playlists: PlaylistStore,
    onOpenAlbum: (Album) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onPlay: (List<Track>, Int, String) -> Unit,
    onOpenAllTracks: () -> Unit,
) {
    val context = LocalContext.current
    val state by model.page.state.collectAsState()
    val serviceSimilar by model.similar.collectAsState()
    val reposts by model.reposts.collectAsState()
    val allState by remember(model) {
        model.allTracks?.state ?: MutableStateFlow<PageState<List<ArtistTrack>>>(PageState.Loading)
    }.collectAsState()
    val liked by library.liked.collectAsState()
    val followedArtists by playlists.artists.collectAsState()
    var repostsOpen by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)
    val loaded = (state as? PageState.Loaded)?.value
    val artist = loaded?.artist
    val title = artist?.name ?: name
    val fallback = Service.fromRef(ref)?.let { t(it.info.name) }.orEmpty()
    val stats = PageText.artistStats(artist, fallback, I18n.lang) { I18n.translate(it) }
    val similar = remember(liked, serviceSimilar, artist?.ref) {
        artist?.let { SimilarArtists.forArtist(liked, serviceSimilar, it.ref) }.orEmpty()
    }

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
                followed = artist?.let { shown -> followedArtists.any { it.artist.ref == shown.ref } },
                onFollow = {
                    val shown = artist ?: return@PageHeader
                    val now = playlists.toggleFollow(shown)
                    Toast.makeText(context, if (now) t("Вы подписаны") else t("Подписка отменена"), Toast.LENGTH_SHORT).show()
                },
            )
        }
        when (val current = state) {
            PageState.Loading -> item(key = "loading") { ArtistSkeleton() }
            is PageState.Failed -> item(key = "failed") { PageFailure(current.message, Modifier.padding(horizontal = PageGutter)) }
            is PageState.Loaded -> {
                val sections = ArtistSections(
                    title = title,
                    artistName = current.value.artist.name,
                    tracks = current.value.tracks,
                    albums = current.value.albums,
                    reposts = reposts,
                    similar = similar,
                    allTracksCount = allState.loadedSize(),
                    hasAllTracks = model.allTracks != null,
                    playing = playing,
                    repostsOpen = repostsOpen,
                )
                loadedItems(sections, onOpenAlbum, onOpenArtist, onPlay, onOpenAllTracks) { repostsOpen = !repostsOpen }
            }
        }
    }
}

/** Что показывают разделы под шапкой. */
private class ArtistSections(
    val title: String,
    val artistName: String,
    val tracks: List<Track>,
    val albums: List<Album>,
    val reposts: List<Track>,
    val similar: List<Artist>,
    val allTracksCount: Int?,
    val hasAllTracks: Boolean,
    val playing: String?,
    val repostsOpen: Boolean,
)

private fun LazyListScope.loadedItems(
    sections: ArtistSections,
    onOpenAlbum: (Album) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onPlay: (List<Track>, Int, String) -> Unit,
    onOpenAllTracks: () -> Unit,
    onToggleReposts: () -> Unit,
) {
    val tracks = sections.tracks
    if (tracks.isNotEmpty()) {
        item(key = "popular-title") { SectionTitle(t("Популярное"), Modifier.padding(horizontal = PageGutter)) }
        val shown = tracks.take(POPULAR_ROWS)
        items(shown.size, key = { "popular-${shown[it].ref}" }) { index ->
            val prefContext = androidx.compose.ui.platform.LocalContext.current
            TrackRow(
                shown[index],
                onClick = { com.folzy.sonar.features.settings.MobilePlaybackRules.row(tracks, index, com.folzy.sonar.features.settings.followRows(prefContext), { pick, at -> onPlay(pick, at, sections.title) }) },
                playing = shown[index].ref == sections.playing,
                libraryDensity = LocalLibraryDensity.current.choice,
                modifier = Modifier.padding(horizontal = PageGutter),
            )
        }
        if (sections.hasAllTracks) {
            item(key = "all-tracks") { AllTracksLink(sections.allTracksCount, onOpenAllTracks, Modifier.padding(horizontal = PageGutter)) }
        }
    }
    val releases = ArtistAlbums.group(sections.albums)
    if (releases.singles.isEmpty()) {
        // Синглов нет (или сервис не знает вид — у всех, кроме Spotify): одна полка; дубли с известным видом склеены,
        // без вида список не меняется.
        if (releases.albums.isNotEmpty()) {
            item(key = "albums-title") { SectionTitle(t("Альбомы и синглы"), Modifier.padding(horizontal = PageGutter)) }
            item(key = "albums") { AlbumsShelf(releases.albums, onOpenAlbum) }
        }
    } else {
        if (releases.albums.isNotEmpty()) {
            item(key = "albums-title") { SectionTitle(t("Альбомы"), Modifier.padding(horizontal = PageGutter)) }
            item(key = "albums") { AlbumsShelf(releases.albums, onOpenAlbum) }
        }
        item(key = "singles-title") { SectionTitle(t("Синглы и EP"), Modifier.padding(horizontal = PageGutter)) }
        item(key = "singles") { AlbumsShelf(releases.singles, onOpenAlbum) }
    }
    if (sections.reposts.isNotEmpty()) {
        repostsSection(sections.reposts, sections.artistName, sections.repostsOpen, onToggleReposts, sections.playing, onPlay)
    }
    if (sections.similar.isNotEmpty()) {
        item(key = "similar-title") { SectionTitle(t("Похожие"), Modifier.padding(horizontal = PageGutter)) }
        item(key = "similar") { SimilarShelf(sections.similar, onOpenArtist) }
    }
}
