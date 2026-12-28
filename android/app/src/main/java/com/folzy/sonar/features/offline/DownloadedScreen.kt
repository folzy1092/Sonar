package com.folzy.sonar.features.offline

import com.folzy.sonar.playback.blend.SetList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.library.ListEmpty
import com.folzy.sonar.features.library.ListToolsMenu
import com.folzy.sonar.features.library.TrackListLogic
import com.folzy.sonar.features.library.TrackListScreen
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.flow.Flow

// «Скачанное» — страница списка с крупным значком загрузки (ветка `.downloaded` в `PlaylistScreen` iPhone): треки, лежащие
// на телефоне файлом. Свайп и «Удалить загрузку» в меню трека стирают файл; «Удалить скачанное» — всё сразу, с подтверждением
// размера. Правила и тексты — `DownloadClearLogic`.

private val IconSide = 92.dp
private val IconBox = 100.dp
private const val ICON_ALPHA = 0.92f

@Composable
fun DownloadedScreen(
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    onClose: () -> Unit,
) {
    val store = SonarApp.downloads
    val tracks by store.downloaded.collectAsState()
    val playing by currentRef.collectAsState(initial = null)
    val title = t("Скачанное")
    var asking by remember { mutableStateOf(false) }
    val context = LocalContext.current
    TrackListScreen(
        tracks = tracks,
        title = title,
        subtitle = TrackListLogic.countLine(tracks.size, durationMs = 0, withDuration = false),
        art = {
            Box(Modifier.height(IconBox), contentAlignment = Alignment.Center) {
                Icon(
                    painterResource(R.drawable.ic_download),
                    contentDescription = null,
                    tint = Theme.text.copy(alpha = ICON_ALPHA),
                    modifier = Modifier.size(IconSide),
                )
            }
        },
        empty = if (tracks.isEmpty()) ListEmpty.Downloaded else null,
        currentRef = playing,
        env = env,
        onPlay = { list, index -> onPlay(list, index, title) },
        confirmFileDeletion = true,
        onRemove = { _, track ->
            store.remove(track.ref)
            null // «Отменить» нет: файл стёрт, вернуть можно только скачав заново
        },
        onUndo = {},
        actions = {
            ListToolsMenu(title, tracks, dupes = null, setList = SetList("downloads"))
            if (tracks.isNotEmpty()) {
                CircleButton(R.drawable.ic_trash, t("Удалить скачанное"), onClick = { asking = true }, size = Ctl.l)
            }
        },
    )
    if (asking) {
        ConfirmDialog(
            title = t("Удалить скачанное"),
            message = DownloadClearLogic.clearMessage(tracks.size, store.totalBytes, hasQueue = store.states.value.values.any { it !is DownloadState.Failed }),
            confirmLabel = t("Удалить скачанное"),
            destructive = true,
            onConfirm = {
                asking = false
                store.removeAll()
                toast(context, t("Скачанное удалено"))
                onClose()
            },
            onDismiss = { asking = false },
        )
    }
}
