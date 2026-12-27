package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.LibraryFolders
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.NameDialog
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class FolderRequest(val tree: LibraryFolders, val id: String?, val rename: Boolean = false)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryFolderSheet(
    playlists: List<SonarPlaylist>, owner: Long, open: (String, String) -> Unit, close: () -> Unit,
) {
    val app = LocalContext.current.applicationContext as SonarApp
    val generation = SonarApp.account.ownerGeneration.collectAsState().value
    val server = remember(owner) { app.apiClient.currentBase() }
    val user = remember(owner) { SonarApp.account.user?.id }
    fun current() = owner == SonarApp.account.ownerGeneration.value && server == app.apiClient.currentBase() &&
        user == SonarApp.account.user?.id
    if (generation != owner || !current()) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = remember(owner) { app.foldersFor(server, user) }
    val rows = store.rows.collectAsState().value
    val tree = remember(rows) { LibraryFolders(rows) }
    val scope = rememberCoroutineScope()
    var location by remember { mutableStateOf<String?>(null) }
    val folder = location?.takeIf { it in tree.names }
    var naming by remember { mutableStateOf<FolderRequest?>(null) }
    var removing by remember { mutableStateOf<FolderRequest?>(null) }
    var move by remember { mutableStateOf<Pair<LibraryFolders.Item, LibraryFolders>?>(null) }
    var undo by remember { mutableStateOf<LibraryFolders.Edit?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val target = move?.first
    val children = tree.children(folder).filter { target == null || tree.canMove(target, it) }
    val visible = playlists.filter { tree.playlists[it.id] == folder }
    val root = t("Все плейлисты")
    fun save(edit: LibraryFolders.Edit?, reverse: Boolean = false) {
        if (busy || !current()) return
        if (edit == null) { failure = "Не удалось сохранить изменения папок"; return }
        busy = true
        failure = null
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    SonarApp.account.withCurrentOwner(owner) {
                        current() && edit.after.keys.filter { it.startsWith(LibraryFolders.PLAYLIST) }.all {
                            SonarApp.playlists.playlist(it.removePrefix(LibraryFolders.PLAYLIST)) != null
                        } && store.apply(edit)
                    } == true
                }
                if (ok && current()) {
                    undo = if (reverse) null else edit.undo()
                    move = null
                } else {
                    failure = "Папки изменились на другом устройстве. Повтори действие."
                    move = null
                }
            } finally { busy = false }
        }
    }
    fun begin(item: LibraryFolders.Item) {
        move = item to tree
        failure = null
        location = null
    }
    ModalBottomSheet(onDismissRequest = close, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(contentPadding = PaddingValues(horizontal = Sp.gutter, vertical = Sp.s3),
            verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            item(key = "title") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (folder != null) CircleButton(R.drawable.ic_arrow_left, t("Назад"),
                        { location = tree.parents[folder] }, size = 44.dp, iconSize = 20.dp)
                    Text(tree.names[folder] ?: root, style = TypeScale.sub.style(), color = Theme.text, modifier = Modifier.weight(1f))
                    if (target == null) CircleButton(R.drawable.ic_plus, t("Новая папка"),
                        { if (!busy) naming = FolderRequest(tree, folder) }, size = 44.dp, iconSize = 20.dp)
                }
                if (target != null) {
                    val title = if (target.folder) tree.names[target.id] else playlists.firstOrNull { it.id == target.id }?.name
                    val original = if (target.folder) tree.parents[target.id] else tree.playlists[target.id]
                    Text(t("Переместить в папку") + " · " + title.orEmpty(), style = TypeScale.small.style(), color = Theme.textSecondary)
                    Row {
                        DialogButton(t("Переместить сюда"), { save(move?.second?.move(target, folder)) },
                            enabled = title != null && folder != original && tree.canMove(target, folder) && !busy)
                        DialogButton(t("Отмена"), { move = null; location = original }, enabled = !busy)
                    }
                } else undo?.let { back -> DialogButton(t("Отменить"), { save(back, true) }, enabled = !busy) }
                failure?.let { Text(t(it), style = TypeScale.small.style(), color = Theme.danger) }
            }
            items(children, key = { "folder:" + it }) { id ->
                val title = tree.names.getValue(id)
                val actions = if (target == null) listOf(
                    MenuItem(t("Переименовать"), { naming = FolderRequest(tree, id, true) }),
                    MenuItem(t("Переместить в папку"), { begin(LibraryFolders.Item(id, true)) }),
                    MenuItem(t("Удалить"), { removing = FolderRequest(tree, id) }, destructive = true),
                ) else emptyList()
                FolderLine(title, null, actions, !busy) { location = id }
            }
            if (target == null) items(visible, key = { "playlist:" + it.id }) { list ->
                val actions = listOf(MenuItem(t("Переместить в папку"), { begin(LibraryFolders.Item(list.id, false)) }))
                FolderLine(list.name, tracksCount(list.tracks.size), actions, !busy) {
                    if (current() && SonarApp.playlists.playlist(list.id) != null) { close(); open(list.id, list.name) }
                }
            }
        }
    }
    naming?.let { request ->
        val id = request.id
        val rename = request.rename
        NameDialog(if (rename) t("Переименовать") else t("Название папки"),
            if (rename) request.tree.names[id].orEmpty() else "", if (rename) t("Сохранить") else t("Создать"),
            { name ->
                naming = null
                save(if (rename) request.tree.rename(checkNotNull(id), name) else request.tree.create(name, id))
            }, { naming = null })
    }
    removing?.let { request ->
        ConfirmDialog(t("Удалить папку?"), t("Содержимое вернётся в «Все плейлисты»."), t("Удалить"), {
            removing = null
            save(request.tree.remove(checkNotNull(request.id)))
        }, { removing = null }, destructive = true)
    }
}

@Composable
private fun FolderLine(name: String, subtitle: String?, actions: List<MenuItem>, enabled: Boolean, tap: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).pressable(enabled = enabled, onClick = tap).padding(vertical = Sp.s3),
            horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(if (subtitle == null) R.drawable.ic_grid else R.drawable.ic_library), null, tint = Theme.textSecondary)
            Column(Modifier.weight(1f)) {
                Text(name, style = TypeScale.body.style(), color = Theme.text)
                subtitle?.let { Text(it, style = TypeScale.small.style(), color = Theme.textSecondary) }
            }
            Icon(painterResource(R.drawable.ic_chevron_right), null, tint = Theme.textSecondary)
        }
        if (actions.isNotEmpty()) Box {
            CircleButton(R.drawable.ic_more, t("Ещё") + " · " + name, { if (enabled) expanded = true }, size = 44.dp, iconSize = 18.dp)
            PopupMenu(expanded && enabled, { expanded = false }, actions)
        }
    }
}
