package com.folzy.sonar.features.player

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
import androidx.compose.material3.TextField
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
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.BookmarkAction
import com.folzy.sonar.playback.LyricsTarget
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.Recording
import com.folzy.sonar.playback.TrackBookmarks
import com.folzy.sonar.playback.TrackMoment
import com.folzy.sonar.playback.bookmarkWork
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Та же проверка доступности перемотки, что и для строк текста, с точным вхождением в очередь. */
internal class BookmarkSource private constructor(
    val target: LyricsTarget, val at: Long, val work: String, val server: String?, val user: String?, val owner: Long,
) {
    val recording = Recording(target.ref, target.durationMs)

    fun current(app: SonarApp, state: PlaybackState, generation: Long) =
        owner == generation && user == SonarApp.account.user?.id && server == app.apiClient.currentBase() &&
            state.lyricsTarget == target && allowed(state, target.ref)

    companion object {
        fun allowed(state: PlaybackState, ref: String) = state.lyricsTarget?.let {
            it.ref == ref && it.owner == PlaybackCommands.accountGeneration && !state.keepPartyHead &&
                Recording(ref, it.durationMs).valid() && PlaybackCommands.forwarder?.isActive != true
        } == true

        fun capture(app: SonarApp, shown: PlaybackState): BookmarkSource? {
            val live = PlaybackService.state.value
            val track = live.current ?: return null
            val target = live.lyricsTarget ?: return null
            if (target != shown.lyricsTarget || !allowed(live, track.ref)) return null
            return BookmarkSource(target, live.positionMs, bookmarkWork(track.title, track.artist),
                app.apiClient.currentBase(), SonarApp.account.user?.id, SonarApp.account.ownerGeneration.value)
        }
    }
}

private fun stamp(ms: Long) = formatDuration(ms.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrackBookmarkSheet(source: BookmarkSource, player: PlayerController, dismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext as SonarApp
    val state by PlaybackService.state.collectAsState()
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    if (!source.current(app, state, owner)) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    val scope = rememberCoroutineScope()
    val store = remember(source) { TrackBookmarks(app.noBackupFilesDir, source.server, source.user) }
    var rows by remember(source) { mutableStateOf<List<TrackMoment>?>(null) }
    var label by remember(source) { mutableStateOf("") }
    var delete by remember(source) { mutableStateOf<TrackMoment?>(null) }
    var bind by remember(source) { mutableStateOf<TrackMoment?>(null) }
    var busy by remember(source) { mutableStateOf(false) }
    var failed by remember(source) { mutableStateOf(false) }
    fun current() = source.current(app, PlaybackService.state.value, SonarApp.account.ownerGeneration.value)
    fun seek(mark: TrackMoment) {
        if (!current()) return
        with(source.target) { player.seekTimeline(mark.at, ref, position, context, durationMs, epoch) }
        dismiss()
    }
    fun edit(done: () -> Unit = {}, action: () -> List<TrackMoment>) {
        if (busy || !current()) return
        busy = true
        failed = false
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { action() }
                if (current()) {
                    rows = result
                    done()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(source) { edit { store.read() } }
    val version = source.recording
    val visible = remember(rows, source) {
        rows.orEmpty().filter { it.action(version, source.work) != BookmarkAction.Hidden }.sortedBy { it.at }
    }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(contentPadding = PaddingValues(horizontal = Sp.gutter, vertical = Sp.s3),
            verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            item {
                Text(t("Закладки трека"), style = TypeScale.sub.style(), color = Theme.text)
                Text(t("Закладки видны только тебе на этом устройстве."), style = TypeScale.small.style(), color = Theme.textSecondary)
                TextField(label, { if (it.codePointCount(0, it.length) <= 80) label = it },
                    modifier = Modifier.fillMaxWidth().padding(top = Sp.s2), enabled = !busy && rows != null,
                    singleLine = true, label = { Text(t("Короткая подпись")) })
                DialogButton(t("Добавить закладку") + " · " + stamp(source.at), {
                    val saved = rows ?: return@DialogButton
                    val input = label
                    edit(done = { label = "" }) { store.add(saved, version, source.work, source.at, input, ::current) }
                }, enabled = !busy && rows != null && source.at in 0L until version.duration)
                if (failed) Text(t("Не удалось сохранить изменения на этом устройстве"), color = Theme.danger)
                else if (busy) Text(t("Загрузка…"), color = Theme.textSecondary)
                else if (visible.isEmpty()) Text(t("Закладок пока нет"), color = Theme.textSecondary)
            }
            items(visible, key = { it.id }) { mark ->
                val action = mark.action(version, source.work)
                val outside = action == BookmarkAction.Outside
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).pressable(enabled = !busy && !outside, onClick = {
                        if (action == BookmarkAction.Seek) seek(mark) else if (action == BookmarkAction.Ask) bind = mark
                    }).padding(vertical = Sp.s2)) {
                        val time = stamp(mark.at)
                        Text(if (outside) time else t("Перейти к {time}", mapOf("time" to time)), color = Theme.text, style = TypeScale.body.style())
                        if (mark.label.isNotBlank()) Text(mark.label, color = Theme.textSecondary, style = TypeScale.small.style())
                        if (action != BookmarkAction.Seek) Text(t(if (outside) "В этой версии нет такого момента" else "Другая версия трека"),
                            color = Theme.textSecondary, style = TypeScale.small.style())
                    }
                    CircleButton(R.drawable.ic_trash, t("Удалить") + " " + stamp(mark.at), { if (!busy) delete = mark },
                        size = 44.dp, iconSize = 18.dp)
                }
            }
        }
    }
    delete?.let { mark ->
        ConfirmDialog(t("Удалить закладку?"), stamp(mark.at) + " " + mark.label, t("Удалить"), {
            delete = null
            val snapshot = rows.orEmpty()
            edit { store.remove(snapshot, mark, ::current) }
        }, { delete = null }, destructive = true)
    }
    bind?.let { mark ->
        val question = t("Перейти к {time} в этой версии и сохранить привязку?", mapOf("time" to stamp(mark.at)))
        ConfirmDialog(t("Другая версия трека"), stamp(mark.recording.duration) + " → " + stamp(version.duration) + "\n" + question,
            t("Привязать"), {
                bind = null
                val snapshot = rows.orEmpty()
                edit(done = { seek(mark) }) { store.bind(snapshot, mark, version, source.work, ::current) }
            }, { bind = null })
    }
}
