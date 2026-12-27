package com.folzy.sonar.features.library

import com.folzy.sonar.playback.AlbumOrigin
import com.folzy.sonar.playback.QueueOrigins
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import com.folzy.sonar.features.offline.DownloadReport
import com.folzy.sonar.features.offline.downloadProblem
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.offline.DownloadAllButton
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.theme.LocalLibraryDensity
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.theme.Sp

// Страница альбома — порт `AlbumScreen` iPhone (`ios/Sonar/Features/Library/ArtistAlbumScreens.swift`): шапка с обложкой
// 220, подпись «Исполнитель · год · N треков» и список треков. «В медиатеку», «Поделиться» и «потянуть вниз» — позже.

private const val SKELETON_ROWS = 8

@Composable
fun AlbumScreen(
    model: AlbumModel,
    title: String,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String, origins: QueueOrigins) -> Unit,
) {
    val state by model.page.state.collectAsState()
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)
    val loaded = (state as? PageState.Loaded)?.value
    val album = loaded?.album
    val shownTitle = album?.title ?: title
    val tracks = loaded?.tracks.orEmpty()
    val following = com.folzy.sonar.features.settings.mobileFlag(com.folzy.sonar.features.settings.MobileOption.FOLLOW, true)
    fun play(index: Int, rows: List<Int> = tracks.indices.toList()) {
        val source = album ?: return
        onPlay(rows.map(tracks::get), index, shownTitle, AlbumOrigin.origins(source.ref, tracks, rows))
    }
    val subtitle = PageText.albumSubtitle(album, tracks.size, I18n.lang) { I18n.translate(it) }

    LazyColumn(
        state = listState,
        modifier = env.modifier,
        contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
    ) {
        item(key = "header") {
            PageHeader(
                cover = album?.coverUrl,
                avatar = false,
                title = shownTitle,
                subtitle = subtitle,
                tracks = tracks,
                onPlay = { _, index -> play(index) },
                onShuffle = { play(0, tracks.indices.shuffled()) },
                modifier = Modifier.padding(horizontal = PageGutter),
                actions = { DownloadAllButton(tracks) },
            )
        }
        when (val current = state) {
            PageState.Loading -> item(key = "loading") {
                SkeletonHost(Modifier.padding(horizontal = PageGutter).padding(top = Sp.s5)) { TrackRowsSkeleton(rows = SKELETON_ROWS) }
            }
            is PageState.Failed -> item(key = "failed") { PageFailure(current.message, Modifier.padding(horizontal = PageGutter)) }
            is PageState.Loaded -> {
                item(key = "download-summary") { DownloadReport(tracks, Modifier.padding(horizontal = PageGutter)) }
                item(key = "gap") { Spacer(Modifier.padding(top = ALBUM_LIST_GAP)) }
                items(tracks.size, key = { "track-${tracks[it].ref}-$it" }) { index ->
                    TrackRow(
                        tracks[index],
                        onClick = { if (following) play(index) else play(0, listOf(index)) },
                        downloadError = downloadProblem(tracks[index].ref),
                        libraryDensity = LocalLibraryDensity.current.choice,
                        modifier = Modifier.padding(horizontal = PageGutter),
                    )
                }
            }
        }
    }
}

private val ALBUM_LIST_GAP = Sp.s4
