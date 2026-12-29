package com.folzy.sonar.features.library

import com.folzy.sonar.playback.blend.SetList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.features.offline.DownloadAllButton
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.flow.Flow

// Любимые — страница списка с крупным сердцем вместо обложки (`bigIcon(.heart)` в `PlaylistScreen` iPhone).

private val HeartSide = 92.dp
private val HeartBox = 100.dp
private const val HEART_ALPHA = 0.92f

@Composable
fun LikedScreen(
    store: LibraryStore,
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
) {
    val allTracks by store.liked.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val downloaded by SonarApp.downloads.downloaded.collectAsState()
    // офлайн: только то, что есть на телефоне (`docs/OFFLINE.md` §6); ключ — скачанное, иначе список не обновится по ходу загрузки
    val tracks = remember(allTracks, offline, downloaded) { if (offline) SonarApp.offline.filter.tracks(allTracks) else allTracks }
    val playing by currentRef.collectAsState(initial = null)
    val backend = remember(store) { TrackListBackend.liked(store) }
    val title = t("Любимые")
    TrackListScreen(
        showDownloads = true,
        batchSource = DupesSource.Liked,
        tracks = tracks,
        title = title,
        subtitle = if (offline) OfflineFilter.countText(tracks.size, allTracks.size) else TrackListLogic.countLine(tracks.size, durationMs = 0, withDuration = false),
        art = {
            Box(Modifier.height(HeartBox), contentAlignment = Alignment.Center) {
                Icon(
                    painterResource(R.drawable.ic_heart_fill),
                    contentDescription = null,
                    tint = Theme.text.copy(alpha = HEART_ALPHA),
                    modifier = Modifier.size(HeartSide),
                )
            }
        },
        empty = TrackListLogic.emptyKind(tracks, liked = true, filteredOffline = offline && allTracks.isNotEmpty()),
        currentRef = playing,
        env = env,
        onPlay = { list, index -> onPlay(list, index, title) },
        onRemove = { index, track -> TrackListLogic.undoFor(backend.remove(index, track)) },
        onUndo = { backend.restore(it.spots) },
        // в офлайне список не правим: индексы отфильтрованного списка не совпадают с настоящими
        removable = !offline,
        actions = { DownloadAllButton(tracks) },
        headerMenu = { showUndo, repair ->
            ListToolsMenu(title, tracks, DupesSource.Liked.takeIf { !offline }, showUndo, setTracks = allTracks, setList = SetList("liked"), repair = repair)
        },
    )
}
