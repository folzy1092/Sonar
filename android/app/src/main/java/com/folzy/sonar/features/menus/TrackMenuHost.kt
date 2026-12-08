package com.folzy.sonar.features.menus

import android.content.Intent
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.features.library.AddToPlaylistSheet
import com.folzy.sonar.features.offline.DownloadMenuLogic
import com.folzy.sonar.ui.components.LocalTrackMenu
import com.folzy.sonar.ui.components.TrackMenuOpener

// Один хост меню трека на всё приложение (корень, над вкладками): строки списков открывают его через `LocalTrackMenu`,
// а он держит состояние «меню для трека X, а убрать из списка — вот так» и показывает `TrackSheet` или
// `AddToPlaylistSheet`. Переходы к артисту и альбому — через навигацию корня.

private class TrackMenuRequest(val track: Track, val remove: (() -> Unit)?)

@Composable
fun TrackMenuHost(
    library: LibraryStore,
    playlists: PlaylistStore,
    onOpenArtist: (ArtistRef) -> Unit,
    onOpenAlbum: (AlbumRef) -> Unit,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    var request by remember { mutableStateOf<TrackMenuRequest?>(null) }
    var adding by remember { mutableStateOf<Track?>(null) }
    val opener = remember { TrackMenuOpener { track, remove -> request = TrackMenuRequest(track, remove) } }
    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    CompositionLocalProvider(LocalTrackMenu provides opener) { content() }

    request?.let { open ->
        val track = open.track
        val liked by library.likedRefs.collectAsState()
        val downloads = SonarApp.downloads
        // строка «Скачать» живёт состоянием очереди и списком скачанного: прогресс идёт, пока лист открыт
        val states by downloads.states.collectAsState()
        val downloaded by downloads.downloaded.collectAsState()
        val downloadRow = remember(track, states, downloaded) {
            DownloadMenuLogic.row(track, downloads.isDownloaded(track.ref), states[track.ref])
        }
        // действия закрывают лист и только потом делают дело: переход или тост поверх открытого листа не нужен
        fun closing(action: () -> Unit): () -> Unit = {
            request = null
            action()
        }
        TrackSheet(
            track = track,
            liked = track.ref in liked,
            canRemove = open.remove != null,
            download = downloadRow,
            actions = TrackSheetActions(
                onToggleLike = { library.toggleLike(track) },
                onAddToPlaylist = closing { adding = track },
                onAddToQueue = closing {
                    onAddToQueue(track)
                    say(t("Добавлено в очередь"))
                },
                onPlayNext = closing {
                    onPlayNext(track)
                    say(t("Сыграет следующим"))
                },
                onOpenArtist = closing { TrackMenuLogic.artist(track)?.let(onOpenArtist) },
                onOpenAlbum = closing { TrackMenuLogic.album(track)?.let(onOpenAlbum) },
                onDownload = closing {
                    downloads.download(track)
                    // в офлайне хранилище само скажет «Нет доступа к сети» — второй тост «Скачиваю» был бы враньём
                    if (!SonarApp.offline.isOn) say(DownloadMenuLogic.startedToast(track))
                },
                onRemoveDownload = closing {
                    downloads.remove(track.ref)
                    say(t("Загрузка удалена"))
                },
                onRemove = closing { open.remove?.invoke() },
                onShare = closing { share(context, track) },
            ),
            onDismiss = { request = null },
        )
    }
    adding?.let { track ->
        AddToPlaylistSheet(
            track = track,
            store = playlists,
            onDone = { message ->
                adding = null
                say(message)
            },
            onDismiss = { adding = null },
        )
    }
}

/** Системное «Поделиться»: «Исполнитель — Трек» и ссылка сервиса. */
private fun share(context: android.content.Context, track: Track) {
    val text = TrackMenuLogic.shareText(track) ?: return
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, t("Поделиться")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
