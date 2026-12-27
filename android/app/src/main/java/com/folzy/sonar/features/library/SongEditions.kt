package com.folzy.sonar.features.library

import android.content.Context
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
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.Editions
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.eqLocalId
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.R
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.QueueOrigins
import com.folzy.sonar.playback.origin
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SongEditions(source: DupesSource, tracks: List<Track>, generation: Long, dismiss: () -> Unit) {
    val app = LocalContext.current.applicationContext as SonarApp
    val owner = SonarApp.account.ownerGeneration.collectAsState().value
    val user = SonarApp.account.user?.id
    val server = app.apiClient.currentBase()
    val key = remember(generation) { eqLocalId(server.orEmpty() + "\u0000" + (user?.let { "u:$it" } ?: "guest")) }
    val prefs = remember { app.getSharedPreferences("versions-v1", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    fun current() = generation == SonarApp.account.ownerGeneration.value && user == SonarApp.account.user?.id &&
        server == app.apiClient.currentBase() && key == eqLocalId(server.orEmpty() + "\u0000" + (user?.let { "u:$it" } ?: "guest"))
    if (generation != owner || !current()) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    var exclusions by remember(key) { mutableStateOf(prefs.getStringSet(key, null).orEmpty().toSet()) }
    var results by remember(tracks, exclusions) { mutableStateOf<Editions.Results?>(null) }
    var busy by remember(key) { mutableStateOf(false) }
    var failed by remember(key) { mutableStateOf(false) }
    LaunchedEffect(tracks, exclusions) {
        val value = withContext(Dispatchers.Default) { Editions.groups(tracks, exclusions) }
        if (current()) results = value
    }
    fun store(pair: String, split: Boolean) {
        if (busy || !current()) return
        val next = if (split) exclusions + pair else exclusions - pair
        busy = true
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) { current() && prefs.edit().putStringSet(key, next).commit() }
                if (ok && current()) exclusions = next
                failed = !ok
            } finally { busy = false }
        }
    }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val data = results
        LazyColumn(contentPadding = PaddingValues(horizontal = Sp.gutter, vertical = Sp.s3),
            verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            item {
                Text(t("Версии песен"), style = TypeScale.h2.style(), color = Theme.text)
                Text(t("Учитываем разные записи одной песни. Лайки и история остаются у каждой записи."),
                    style = TypeScale.small.style(), color = Theme.textSecondary)
                if (failed) Text(t("Не удалось сохранить изменения на этом устройстве"), color = Theme.danger)
            }
            if (data == null || data.groups.isEmpty()) item {
                Text(if (data == null) t("Загрузка…") else t("Версий пока нет"), color = Theme.textSecondary)
            }
            data?.groups?.forEach { group ->
                item(key = "group-" + group.items.first().ref) {
                    Text(group.name, color = Theme.text, style = TypeScale.sub.style())
                }
                items(group.items, key = { it.ref }) { track ->
                    val allowed = playEdition(source, track, generation, false)
                    Row(Modifier.fillMaxWidth().padding(vertical = Sp.s2), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                        CoverImage(track.coverUrl, 40.dp, 8.dp)
                        Column(Modifier.weight(1f)) {
                            Text(track.title, color = Theme.text, style = TypeScale.body.style())
                            Text(track.artist + " · " + track.ref.substringBefore(':').uppercase(),
                                color = Theme.textSecondary, style = TypeScale.small.style())
                            if (track != group.items.first()) {
                                DialogButton(t("Это разные песни"), {
                                    store(Editions.pair(group.items.first().ref, track.ref), true)
                                }, enabled = !busy)
                            }
                            if (!allowed) Text(t("Недоступно"), color = Theme.textSecondary, style = TypeScale.small.style())
                        }
                        if (allowed) CircleButton(R.drawable.ic_play_fill, t("Слушать") + " · " + track.title,
                            { if (current()) playEdition(source, track, generation, true) }, size = 44.dp, iconSize = 18.dp)
                    }
                }
            }
            if (!data?.separated.isNullOrEmpty()) item {
                Text(t("Разъединённые версии"), style = TypeScale.sub.style(), color = Theme.text)
            }
            items(data?.separated.orEmpty()) { (a,b) ->
                Text(a.title + " · " + b.title, color = Theme.text)
                DialogButton(t("Вернуть в группу"), { store(Editions.pair(a.ref, b.ref), false) }, enabled = !busy)
            }
        }
    }
}

/** Проверяем выбранную запись и её доступный исходный слот повторно в момент запуска. */
private fun playEdition(source: DupesSource, track: Track, owner: Long, submit: Boolean): Boolean {
    if (owner != SonarApp.account.ownerGeneration.value || !track.available || SonarApp.removedTracks.isMarked(track.ref) ||
        OfflineFlag.isOn && !SonarApp.offline.isAvailable(track.ref)) return false
    var origins = QueueOrigins()
    val title = when (source) {
        DupesSource.Liked -> {
            if (track !in SonarApp.library.liked.value) return false
            t("Любимые")
        }
        is DupesSource.Playlist -> {
            val store = SonarApp.playlists
            val list = store.playlist(source.id) ?: return false
            val current = store.selection(list, store.ownerGeneration(), OfflineFlag.isOn)
            val slot = list.tracks.indexOf(track)
            if (!current.access.allowsIndex(slot)) return false
            current.origin(slot)?.let { origins = QueueOrigins(playlists = mapOf(0 to it)) }
            list.name
        }
    }
    if (submit) PlayerController.playFromSheet(listOf(track), 0, title, submit = { list, index, name ->
        if (owner == SonarApp.account.ownerGeneration.value) PlaybackCommands.play(list, index, name, origins)
    })
    return true
}
