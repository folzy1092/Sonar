package com.folzy.sonar.features.player

import com.folzy.sonar.playback.visibleInShelf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackSnapshot
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.QueueLabel
import com.folzy.sonar.playback.QueueShelf
import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.playback.reopen
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.components.NameDialog
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QueueShelfEntry(state: PlaybackState) {
    val app = LocalContext.current.applicationContext as SonarApp
    val account = SonarApp.account
    val owner = account.ownerGeneration.collectAsState().value
    val privacy = privateListening.state.collectAsState().value
    val visibility = SonarApp.privacy.values.collectAsState().value
    val playlists = SonarApp.playlists.playlists.collectAsState().value
    val hidden = remember(visibility, playlists) {
        playlists.filter { it.hidden }.mapTo(SonarApp.privacy.hiddenPlaylists().toHashSet()) { it.id }
    }
    if (privacy.active || state.current != null && privacy.mark != state.visibilityMark || SonarApp.blendParty.isActive ||
        state.fixedTempoTitle != null || !state.queueOrigins.visibleInShelf(hidden) || PlaybackCommands.forwarder?.isActive == true
    ) return
    val server = app.apiClient.currentBase()
    val user = account.user?.id
    var opened by remember(owner, server, privacy, hidden) { mutableStateOf(false) }
    DialogButton(t("Мои очереди"), { opened = true })
    if (!opened) return
    val shelf = remember(owner, server) { QueueShelf(app.noBackupFilesDir, server, user) }
    val scope = rememberCoroutineScope()
    var rows by remember(shelf) { mutableStateOf<List<QueueLabel>?>(null) }
    var naming by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf<QueueLabel?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    fun current() = owner == account.ownerGeneration.value && account.user?.id == user &&
        server == app.apiClient.currentBase() && privacy == privateListening.state.value &&
        visibility == SonarApp.privacy.values.value && playlists == SonarApp.playlists.playlists.value
    fun act(message: String, action: suspend () -> Unit) {
        if (busy || !current()) return
        busy = true
        failure = null
        scope.launch {
            try {
                action()
                if (opened && current()) rows = withContext(Dispatchers.IO) { shelf.labels() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failure = message
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(shelf) { act("Не получилось") {} }
    fun open(row: QueueLabel) = act("Не удалось открыть очередь") {
        val service = checkNotNull(PlaybackCommands.handoffService())
        val revision = PlaybackCommands.intentGeneration
        val offline = OfflineFlag.isOn
        val queue = withContext(Dispatchers.IO) {
            val files = mutableMapOf<String, Boolean>()
            shelf.open(row).reopen(offline) { track ->
                track.available && !SonarApp.removedTracks.isMarked(track.ref) && (!offline || files.getOrPut(track.ref) {
                    val file = SonarApp.downloads.localFile(track.ref) ?: SonarApp.waveCache.localFile(track.ref)
                    file != null && file.isFile && file.canRead() && file.length() > 0
                })
            }
        }
        check(current() && revision == PlaybackCommands.intentGeneration && offline == OfflineFlag.isOn &&
            service === PlaybackCommands.handoffService() && queue != null && service.openQueue(state, queue))
        opened = false
    }

    ModalBottomSheet(onDismissRequest = { opened = false }, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(contentPadding = PaddingValues(horizontal = Sp.gutter, vertical = Sp.s3),
            verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            item {
                Text(t("Мои очереди"), style = TypeScale.sub.style(), color = Theme.text)
                Text(t("Очереди хранятся на этом устройстве и открываются на паузе."),
                    style = TypeScale.small.style(), color = Theme.textSecondary)
                if (state.current != null) DialogButton(t("Сохранить очередь"), { naming = true },
                    enabled = !busy && state.queue.size <= PlaybackSnapshot.MAX_TRACKS)
                if (busy) Text(t("Загрузка…"), color = Theme.textSecondary)
                failure?.let { Text(t(it), color = Theme.danger) }
            }
            items(rows.orEmpty(), key = { it.id }) { row ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).pressable(enabled = !busy, onClick = { open(row) }).padding(vertical = Sp.s2)) {
                        Text(row.name, style = TypeScale.body.style(), color = Theme.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(row.title, style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(formatDuration(row.ms.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) + " · " + tracksCount(row.count),
                            style = TypeScale.small.style(), color = Theme.textSecondary)
                    }
                    CircleButton(R.drawable.ic_trash, t("Удалить очередь «{name}»?", mapOf("name" to row.name)),
                        { if (!busy) delete = row }, size = 44.dp, iconSize = 18.dp)
                }
            }
        }
    }
    if (naming) NameDialog(t("Название очереди"), "", t("Сохранить"), onConfirm = { name ->
        naming = false
        act("Не удалось сохранить") {
            val source = checkNotNull(PlaybackCommands.handoffService()?.captureQueue(state))
            withContext(Dispatchers.IO) { shelf.save(name, source, ::current) }
        }
    }, onDismiss = { naming = false })
    delete?.let { row ->
        ConfirmDialog(t("Удалить очередь «{name}»?", mapOf("name" to row.name)), row.title, t("Удалить"), {
            delete = null
            act("Не получилось") { withContext(Dispatchers.IO) { shelf.delete(row, ::current) } }
        }, { delete = null }, destructive = true)
    }
}
