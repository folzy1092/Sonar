package com.folzy.sonar.features.social

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.rooms.RoomSelection
import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

private const val PAGE_SIZE = 5

@Composable
internal fun RoomSelectionDialog(selection: RoomSelection) {
    val next by selection.preview.collectAsState()
    val preview = next ?: return
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val reachable by SonarApp.account.reachable.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val privacy by SonarApp.privacy.roomGeneration.collectAsState()
    val listening by privateListening.state.collectAsState()
    val sync by SonarApp.sync.status.collectAsState()
    val valid = remember(preview, owner, reachable, offline, privacy, listening, sync) { selection.allowed() }
    if (!valid) {
        LaunchedEffect(preview) { if (selection.preview.value === preview) selection.clear() }
        return
    }
    val title = t("Треки из комнаты")
    val pages = (preview.tracks.size + PAGE_SIZE - 1) / PAGE_SIZE
    var page by remember(preview) { mutableIntStateOf(0) }
    var failed by remember(preview) { mutableStateOf(false) }
    val context = LocalContext.current
    fun dismiss() {
        if (selection.preview.value === preview) selection.clear()
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        containerColor = Theme.raisedHigh,
        title = { Text("$title · ${tracksCount(preview.tracks.size)}", color = Theme.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                Text(t("Доступные тебе треки из общей очереди. Подборку можно сохранить в новый плейлист."),
                    style = TypeScale.small.style(), color = Theme.textSecondary)
                if (preview.changed) Text(t("Состав изменился. Проверь список перед сохранением."), color = Theme.text)
                for (index in page * PAGE_SIZE until minOf(preview.tracks.size, (page + 1) * PAGE_SIZE)) {
                    val track = preview.tracks[index]
                    val name = listOf(track.artist, track.title).filter { it.isNotBlank() }.joinToString(" — ")
                    Text("${index + 1}. $name", style = TypeScale.body.style(), color = Theme.text)
                }
                if (pages > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    DialogButton(t("Назад"), { page-- }, enabled = page > 0)
                    Text("${page + 1} / $pages", color = Theme.text)
                    DialogButton(t("Далее"), { page++ }, enabled = page + 1 < pages)
                }
                if (failed) Text(t("Не удалось сохранить плейлист. Попробуй ещё раз."), color = Theme.danger)
            }
        },
        dismissButton = { DialogButton(t("Закрыть"), ::dismiss) },
        confirmButton = {
            DialogButton(t("Сохранить подборку"), {
                when (selection.store(preview, title)) {
                    RoomSelection.Outcome.Saved -> Toast.makeText(context, t("Сохранено в мои плейлисты"), Toast.LENGTH_SHORT).show()
                    RoomSelection.Outcome.Failed -> failed = true
                    else -> Unit
                }
            })
        },
    )
}
