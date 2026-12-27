package com.folzy.sonar.features.player.blend

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.blend.BlendNext
import com.folzy.sonar.core.blend.BlendView
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.playback.QueueLibrary
import com.folzy.sonar.playback.blend.SetPair
import com.folzy.sonar.playback.blend.SetPairFiles
import com.folzy.sonar.playback.blend.playedSet
import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun SetPair.canReplay(): Boolean {
    val source = playlist
    val library = QueueLibrary(SonarApp.playlists, false) { true }
    return listOf(from, to).all { side ->
        side.available && !SonarApp.removedTracks.isMarked(side.ref) &&
            (source == null || side.itemId == null || library.allows(PlaylistOrigin(source, side.itemId, 0), side.track()))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SetMapButton(open: Boolean, enabled: Boolean, show: (Boolean) -> Unit, entry: Boolean = true) {
    val app = LocalContext.current.applicationContext as SonarApp
    val owner = SonarApp.account.ownerGeneration.collectAsState().value
    val user = SonarApp.account.user?.id
    val server = app.apiClient.currentBase()
    val privacy = privateListening.state.collectAsState().value
    val sources = SonarApp.playlists.playlists.collectAsState().value
    val access = SonarApp.privacy.values.collectAsState().value
    val hidden = remember(sources, access) {
        sources.filter { it.hidden }.mapTo(SonarApp.privacy.hiddenPlaylists().toHashSet()) { it.id }
    }
    val current = playedSet.pairs.collectAsState().value
    val recent = remember(current, privacy, hidden) {
        if (playedSet.visible()) current.filter { it.playlist !in hidden } else emptyList()
    }
    val files = remember(owner, server) { SetPairFiles(app.noBackupFilesDir, server, user) }
    var saved by remember(files, privacy) { mutableStateOf(emptyList<SetPair>()) }
    var failed by remember(files) { mutableStateOf(false) }
    fun valid() = owner == SonarApp.account.ownerGeneration.value && server == app.apiClient.currentBase() &&
        user == SonarApp.account.user?.id && privateListening.publicSince(privacy.mark) &&
        access == SonarApp.privacy.values.value && sources === SonarApp.playlists.playlists.value
    LaunchedEffect(files, privacy, access, sources) {
        if (privacy.active) return@LaunchedEffect
        val stored = withContext(Dispatchers.IO) { files.list() }
        if (valid()) saved = stored
    }
    val stored = remember(saved, hidden) { saved.filter { it.playlist !in hidden } }
    if (privacy.active || recent.isEmpty() && stored.isEmpty()) {
        LaunchedEffect(open) { if (open) show(false) }
        return
    }
    if (entry) BlendPill(t("Переходы сета"), false, Modifier.fillMaxWidth()) { show(true) }
    if (!open) return
    val scope = rememberCoroutineScope()
    var selected by remember(files, privacy) { mutableStateOf<String?>(null) }
    var removing by remember(files, privacy) { mutableStateOf<SetPair?>(null) }
    var busy by remember(files) { mutableStateOf(false) }
    val savedIds = remember(stored) { stored.mapTo(hashSetOf()) { it.id } }
    var favorites by remember(files) { mutableStateOf(recent.isEmpty()) }
    val rows = if (favorites && stored.isNotEmpty() || recent.isEmpty()) stored else recent
    fun change(row: SetPair, keep: Boolean) {
        if (busy || !valid()) return
        busy = true
        failed = false
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    files.toggle(row, keep, ::valid)
                    files.list()
                }
                if (valid()) saved = result
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    ModalBottomSheet(onDismissRequest = { show(false) }, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(contentPadding = PaddingValues(horizontal = Sp.gutter, vertical = Sp.s3),
            verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                    BlendLabel(t("Переходы сета"))
                    if (stored.isNotEmpty() && recent.isNotEmpty()) {
                        BlendPill(t("Сыгранные пары"), !favorites, Modifier.fillMaxWidth()) { favorites = false; selected = null }
                        BlendPill(t("Сохранённые пары"), favorites, Modifier.fillMaxWidth()) { favorites = true; selected = null }
                    } else BlendLabel(if (recent.isEmpty()) t("Сохранённые пары") else t("Сыгранные пары"))
                    if (failed) Text(t("Не удалось сохранить изменения на этом устройстве"), color = Theme.danger)
                }
            }
            itemsIndexed(rows, key = { _, pair -> pair.id }) { _, row ->
                val expanded = row.id == selected || rows.size == 1
                val savedPair = row.id in savedIds
                BlendCard {
                    Column(Modifier.fillMaxWidth().then(if (rows.size > 1) Modifier.pressable {
                        selected = if (expanded) null else row.id
                    } else Modifier)) {
                        for ((side, ms) in listOf(row.from to row.plan.outMs, row.to to row.plan.inMs)) {
                            Text("${side.position + 1} · ${side.title}", style = TypeScale.body.style(), color = Theme.text)
                            Text(side.artist + " · " + BlendScreensLogic.time(ms),
                                style = TypeScale.small.style(), color = Theme.textSecondary)
                        }
                        Text(t(BlendView.kindText(row.plan.kind).name), style = TypeScale.meta.style(), color = Theme.accent)
                    }
                    if (expanded) {
                        if (enabled && row.canReplay()) {
                            val playing by PlaybackService.state.collectAsState()
                            ClipControls(BlendNext(row.from.ref, row.to.ref, row.plan, 1, 1), null,
                                playing.isPlaying || playing.isLoading, playing.positionMs, playing.timelineEpoch, row) {
                                val now = PlaybackService.state.value
                                valid() && !now.isPlaying && !now.isLoading && now.timelineEpoch == playing.timelineEpoch &&
                                    PlaybackCommands.forwarder?.isActive != true && row.canReplay()
                            }
                        } else Text(t("Недоступно"), style = TypeScale.small.style(), color = Theme.textSecondary)
                        BlendPill(if (savedPair) t("Убрать из сохранённых пар?") else t("Сохранить пару"),
                            savedPair, Modifier.fillMaxWidth(), enabled = !busy) {
                            if (savedPair) removing = row else change(row, true)
                        }
                    }
                }
            }
        }
    }
    removing?.let { row ->
        ConfirmDialog(t("Убрать из сохранённых пар?"), row.from.title + " → " + row.to.title,
            t("Удалить"), { removing = null; change(row, false) }, { removing = null }, destructive = true)
    }
}

@Composable
internal fun CompletedSet() {
    val deep = rememberBlendDeepUser()
    SetMapButton(true, !BlendDeepLock.locked(deep), { if (!it) playedSet.dismiss() }, entry = false)
}
