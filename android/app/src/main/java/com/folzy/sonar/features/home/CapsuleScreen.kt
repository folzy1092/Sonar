package com.folzy.sonar.features.home

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.Covers
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.library.TrackListLogic
import com.folzy.sonar.features.library.TrackListScreen
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.PlaylistCollage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

@Composable
fun CapsuleScreen(player: PlayerController, currentRef: Flow<String?>, env: PageEnv) {
    val capsule = SonarApp.capsule
    LaunchedEffect(capsule) { withContext(Dispatchers.Default) { capsule.refresh() } }
    val all by capsule.tracks.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val downloaded by SonarApp.downloads.downloaded.collectAsState()
    val tracks = remember(all, offline, downloaded) { if (offline) SonarApp.offline.filter.tracks(all) else all }
    val covers = remember(tracks) { Covers.collage(tracks) }
    val playing by currentRef.collectAsState(initial = null)
    val title = t("Капсула дня")
    TrackListScreen(
        tracks = tracks,
        title = title,
        subtitle = TrackListLogic.countLine(tracks.size, tracks.sumOf { it.durationMs.toLong() }, withDuration = true),
        art = { PlaylistCollage(covers, size = 160.dp, cornerRadius = 16.dp) },
        empty = TrackListLogic.emptyKind(tracks, liked = false),
        currentRef = playing,
        env = env,
        onPlay = { list, index -> player.play(list, index, title) },
        removable = false,
        onRemove = { _, _ -> null },
        onUndo = {},
        actions = {
            IconButton(onClick = { tracks.forEach(player::addToQueue) }, enabled = tracks.isNotEmpty()) {
                Icon(painterResource(R.drawable.ic_queue), contentDescription = t("В очередь"))
            }
        },
    )
}
