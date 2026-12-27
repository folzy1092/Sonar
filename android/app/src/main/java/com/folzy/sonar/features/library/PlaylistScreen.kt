package com.folzy.sonar.features.library

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.HiddenPlaylists
import com.folzy.sonar.core.account.PrivacyKey
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.storage.ImportUndo
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistAccess
import com.folzy.sonar.core.storage.entryIds
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.features.offline.DownloadAllButton
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.NameDialog
import com.folzy.sonar.ui.components.PlaylistCollage
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.flow.Flow

// Свой плейлист Sonar — порт ветки `.sonar` из `PlaylistScreen` iPhone: коллаж 220, «N треков, время», «⋯» с
// «Переименовать», «Скрыть из «Все»», «Скрыть от других» / «Показать другим» (`privacy.hidden_playlists`, как на ПК) и «Удалить плейлист». Удалён плейлист (здесь или синком) — экран закрывается сам, когда плейлиста в хранилище больше нет.

private val CollageSide = 220.dp
private val CollageRadius = 24.dp
private const val GLOW_ALPHA = 0.35f

@Composable
fun PlaylistScreen(
    store: PlaylistStore,
    id: String,
    name: String,
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    onClose: () -> Unit,
) {
    val playlist by remember(store, id) { store.playlistFlow(id) }.collectAsState(initial = store.playlist(id))
    val playing by currentRef.collectAsState(initial = null)
    val backend = remember(store, id) { TrackListBackend.playlist(store, id) }
    val current = playlist
    // плейлиста нет (удалили здесь или синк): закрыть экран
    LaunchedEffect(current == null) { if (current == null) onClose() }
    val allTracks = current?.tracks.orEmpty()
    val offline by OfflineFlag.state.collectAsState()
    val accountState by SonarApp.account.state.collectAsState()
    val viewer = (accountState as? AccountState.SignedIn)?.user?.username
    val downloaded by SonarApp.downloads.downloaded.collectAsState()
    // офлайн: только то, что есть на телефоне (`docs/OFFLINE.md` §6)
    val testing by FreeTestMode.owner.collectAsState()
    val limited = remember(current, accountState, testing) {
        current != null && current.owner == null && !current.isCollab &&
            FreeTestMode.quotasOn((accountState as? AccountState.SignedIn)?.user)
    }
    // Ранги вычисляем по полному списку, позиции строк после фильтра — по исходным вхождениям.
    val access = remember(current, limited) {
        if (!limited || current == null) null
        else PlaylistAccess(store.syncEntryIds(current) ?: current.entryIds(), 500)
    }
    val indices = remember(allTracks, offline, downloaded) {
        allTracks.indices.filter { !offline || SonarApp.offline.isAvailable(allTracks[it].ref) }
    }
    val tracks = remember(allTracks, indices) { if (offline) indices.map(allTracks::get) else allTracks }
    val allowed = remember(access, indices) {
        access?.let { policy -> indices.indices.filterTo(hashSetOf()) { policy.allowsIndex(indices[it]) } }
    }
    val playable = remember(tracks, allowed) { if (allowed == null) tracks else tracks.filterIndexed { i, _ -> i in allowed } }
    val title = current?.name ?: name
    TrackListScreen(
        showDownloads = true,
        tracks = tracks,
        title = title,
        subtitle = when {
            current == null -> ""
            offline -> OfflineFilter.countText(tracks.size, allTracks.size)
            else -> TrackListLogic.countLine(current)
        },
        art = {
            PlaylistCollage(
                covers = current?.covers.orEmpty(),
                size = CollageSide,
                cornerRadius = CollageRadius,
                modifier = Modifier.shadow(
                    elevation = 24.dp,
                    shape = RoundedCornerShape(CollageRadius),
                    ambientColor = Theme.glow.copy(alpha = GLOW_ALPHA),
                    spotColor = Theme.glow.copy(alpha = GLOW_ALPHA),
                ),
            )
        },
        empty = TrackListLogic.emptyKind(tracks, liked = false, filteredOffline = offline && allTracks.isNotEmpty()),
        currentRef = playing,
        env = env,
        allowed = allowed,
        onPlay = { list, index ->
            val live = SonarApp.account.user
            if (current != null && store.playlist(id) == current &&
                limited == (current.owner == null && !current.isCollab && FreeTestMode.quotasOn(live)) &&
                viewer == live?.username && index in list.indices
            ) onPlay(list, index, title)
        },
        onRemove = { index, track -> TrackListLogic.undoFor(backend.remove(index, track)) },
        onUndo = { backend.restore(it.spots) },
        removable = !offline,
        titleInHeader = true,
        removeInMenu = !offline,
        actions = { DownloadAllButton(playable) },
        headerMenu = { showUndo ->
            when {
                current == null -> Unit
                // свой плейлист: «⋯» с правками и инструментами списка
                TrackListLogic.showOwnerMenu(current, viewer, offline) -> PlaylistMenu(store, current, showUndo)
                // чужой (совместный, где ты участник) и офлайн: правок нет, экспорт — как на iPhone; дубли — не в офлайне
                else -> ListToolsMenu(title, tracks, DupesSource.Playlist(current.id).takeIf { !offline }, showUndo, setTracks = allTracks)
            }
        },
    )
}

/** «⋯»: переименовать, скрыть и удалить — свои диалоги и тосты, как алерты и плашки iPhone. */
@Composable
private fun PlaylistMenu(store: PlaylistStore, playlist: SonarPlaylist, showUndo: (ListUndo) -> Unit) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var showVersions by remember(playlist.id) { mutableStateOf(false) }
    var undoImport by remember(playlist.id) { mutableStateOf<ImportUndo?>(null) }
    val tools = rememberListToolsState()
    val owner = SonarApp.account.ownerGeneration.collectAsState().value
    val dupes = DupesSource.Playlist(playlist.id)
    // скрыт ли от других в публичном профиле: id в `privacy.hidden_playlists`, уходит на сервер синком
    val privacyValues by SonarApp.privacy.values.collectAsState()
    val hiddenFromOthers = playlist.id in HiddenPlaylists.ids(privacyValues[PrivacyKey.HIDDEN_PLAYLISTS])
    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    val importActions = if (!menu) emptyList() else listOfNotNull(
        store.importUndo(playlist.id)?.let { preview ->
            MenuItem(t("Отменить импорт"), onClick = { undoImport = preview }, destructive = true)
        },
    )
    Box {
        CircleButton(R.drawable.ic_more_h, t("Ещё"), onClick = { menu = true }, size = Ctl.l)
        PopupMenu(
            expanded = menu,
            onDismiss = { menu = false },
            items = listOfNotNull(
                MenuItem(t("Переименовать"), onClick = { renaming = true }),
                if (playlist.owner == null && !playlist.isCollab)
                    MenuItem(t("Версии плейлиста"), onClick = { showVersions = true }) else null,
                MenuItem(
                    label = if (playlist.hidden) t("Показать в «Все»") else t("Скрыть из «Все»"),
                    onClick = {
                        store.setHidden(playlist.id, !playlist.hidden)
                        say(if (playlist.hidden) t("Плейлист снова виден") else t("Плейлист скрыт из «Все»"))
                    },
                ),
                MenuItem(
                    label = if (hiddenFromOthers) t("Показать другим") else t("Скрыть от других"),
                    onClick = {
                        val hidden = SonarApp.privacy.toggleHiddenPlaylist(playlist.id)
                        say(if (hidden) t("Плейлист скрыт от других") else t("Плейлист снова виден в профиле"))
                    },
                ),
            ) + listToolsItems(tools, playlist.name, playlist.tracks, dupes, owner) + importActions + MenuItem(t("Удалить плейлист"), onClick = { deleting = true }, destructive = true),
        )
    }
    ListToolsSheets(tools, playlist.name, playlist.tracks, dupes, showUndo)
    if (showVersions) PlaylistVersionsSheet(store, playlist, owner) { showVersions = false }
    undoImport?.let { preview ->
        ImportUndoDialog(
            preview,
            onDismiss = { undoImport = null },
            onConfirm = {
                undoImport = null
                val applied = SonarApp.account.withCurrentOwner(owner) { store.undoImport(preview) }
                say(when {
                    applied != true -> t("Не удалось отменить импорт")
                    preview.conflicts.isNotEmpty() -> t("Проверь изменённые песни. Мы оставили их в плейлисте.")
                    else -> t("Импорт отменён")
                })
            },
        )
    }
    if (renaming) {
        NameDialog(
            title = t("Переименовать"),
            initial = playlist.name,
            confirmLabel = t("Сохранить"),
            onConfirm = {
                store.rename(playlist.id, it)
                renaming = false
            },
            onDismiss = { renaming = false },
        )
    }
    if (deleting) {
        ConfirmDialog(
            title = t("Удалить плейлист?"),
            message = t("Треки останутся в Любимых и сервисах — удалится только список"),
            confirmLabel = t("Удалить"),
            destructive = true,
            onConfirm = {
                deleting = false
                store.delete(playlist.id)
                say(t("Плейлист «{name}» удалён", mapOf("name" to playlist.name)))
            },
            onDismiss = { deleting = false },
        )
    }
}
