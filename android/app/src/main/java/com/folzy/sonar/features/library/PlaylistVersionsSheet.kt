package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.RemovedTracks
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistVersion
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.core.storage.VersionKind
import com.folzy.sonar.core.storage.VersionReview
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun PlaylistVersion.label(): String {
    val kindLabel = when (kind) {
        VersionKind.Manual -> t("Сохранённая версия")
        VersionKind.BeforeSync -> t("До синхронизации")
        VersionKind.Conflict -> t("Конфликт синхронизации")
        VersionKind.BeforeRestore -> t("До восстановления")
    }
    return kindLabel + " · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(stamp))
}

private fun VersionReview.Change.label(): String = when (this) {
    VersionReview.Change.Added -> t("Добавлено")
    VersionReview.Change.Removed -> t("Убрано")
    VersionReview.Change.Moved -> t("Перемещено")
    VersionReview.Change.Changed -> t("Изменено")
    VersionReview.Change.Same -> t("Без изменений")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaylistVersionsSheet(store: PlaylistStore, list: SonarPlaylist, generation: Long, onDismiss: () -> Unit) {
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    if (owner != generation) {
        LaunchedEffect(owner) { onDismiss() }
        return
    }
    val revision by store.versionRevision.collectAsState()
    val versions = remember(list, revision) { store.versions(list.id) }
    var chosen by remember(list.id) { mutableStateOf<PlaylistVersion?>(null) }
    val selected = chosen?.takeIf { it in versions } ?: versions.firstOrNull()
    val review = remember(list, selected, revision) { selected?.let { store.reviewVersion(list.id, it) } }
    val rows = remember(review) { review?.rows().orEmpty() }
    val removed by SonarApp.removedTracks.refs.collectAsState()
    var confirming by remember { mutableStateOf<VersionReview?>(null) }
    var open by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun commit(target: VersionReview?) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SonarApp.account.withCurrentOwner(generation) {
                    if (target == null) store.saveVersion(list) else store.restoreVersion(target)
                }
            }
            busy = false
            if (result == true) chosen = null
            else error = if (list != store.playlist(list.id)) t("Состав изменился. Сравни версии ещё раз.")
                else t("Не удалось сохранить плейлист. Попробуй ещё раз.")
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background,
    ) {
        Column(Modifier.navigationBarsPadding().fillMaxWidth().padding(horizontal = Sp.gutter)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CircleButton(R.drawable.ic_close, t("Закрыть"), onDismiss, size = Ctl.l)
                Text(t("Версии плейлиста"), Modifier.weight(1f).padding(horizontal = Sp.s2),
                    style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
                if (selected != null) CircleButton(R.drawable.ic_plus, t("Сохранить версию"), { commit(null) }, size = Ctl.l, enabled = !busy)
            }
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                item {
                    Text(t("Сейчас") + " · " + tracksCount(list.tracks.size), style = TypeScale.small.style(), color = Theme.textSecondary)
                    Text(list.name, style = TypeScale.sub.style(), color = Theme.text)
                }
                error?.let { message -> item { Text(message, color = Theme.danger, style = TypeScale.body.style()) } }
                if (selected == null || review == null) {
                    item {
                        ListenCapsule(t("Сохранить версию"), R.drawable.ic_plus, { commit(null) },
                            Modifier.fillMaxWidth(), enabled = !busy, wrapLabel = true)
                    }
                } else {
                    item {
                        val selectable = if (versions.size > 1) Modifier.pressable(role = Role.Button, onClick = { open = true }) else Modifier
                        Row(Modifier.fillMaxWidth().then(selectable).heightIn(min = Ctl.l), verticalAlignment = Alignment.CenterVertically) {
                            Text(selected.label(), Modifier.weight(1f), style = TypeScale.body.style(), color = Theme.accent)
                            if (versions.size > 1) Icon(painterResource(R.drawable.ic_chevron_down), null, Modifier.size(IconSize.m), tint = Theme.accent)
                        }
                        if (open) PopupMenu(true, { open = false }, versions.map { version ->
                            MenuItem(version.label() + " · " + version.name, { chosen = version }, selected = version == selected)
                        })
                        Text(t("В выбранной версии") + " · " + tracksCount(selected.tracks.size), style = TypeScale.small.style(), color = Theme.textSecondary)
                        Text(selected.name, style = TypeScale.sub.style(), color = Theme.text)
                    }
                    item {
                        if (selected.matches(review.before, review.currentIds)) {
                            Text(t("Без изменений"), style = TypeScale.body.style(), color = Theme.textSecondary)
                        } else {
                            ListenCapsule(t("Восстановить версию"), R.drawable.ic_history, { confirming = review },
                                Modifier.fillMaxWidth(), enabled = !busy, wrapLabel = true)
                        }
                    }
                    items(rows) { row ->
                        Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                            val from = row.from?.plus(1)?.toString() ?: "—"
                            val to = row.to?.plus(1)?.toString() ?: "—"
                            Text(row.change.label() + "  " + from + " → " + to, style = TypeScale.small.style(mono = true),
                                color = if (row.change == VersionReview.Change.Same) Theme.textSecondary else Theme.accent)
                            if (row.change == VersionReview.Change.Changed && row.from != null) {
                                val previous = review.before.tracks[row.from]
                                Text(previous.title + " · " + previous.artist, style = TypeScale.small.style(), color = Theme.textSecondary)
                            }
                            Text(row.track.title + " · " + row.track.artist, style = TypeScale.body.style(), color = Theme.text)
                            if (row.track.ref in removed || !row.track.available) {
                                Text(if (row.track.ref in removed) RemovedTracks.label() else t("Трек недоступен"),
                                    style = TypeScale.small.style(), color = Theme.danger)
                            }
                        }
                    }
                }
            }
        }
    }
    confirming?.let { preview ->
        ConfirmDialog(
            title = t("Восстановить версию?"),
            message = preview.selected.name + "\n" + t("Текущая версия останется на этом устройстве."),
            confirmLabel = t("Восстановить версию"),
            onConfirm = { confirming = null; commit(preview) },
            onDismiss = { confirming = null },
        )
    }
}
