package com.folzy.sonar.features.settings

import android.text.format.Formatter
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.blend.AudioStorage
import com.folzy.sonar.playback.blend.BlendAnalysisHub
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.theme.Theme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun playingFiles(): Set<String> {
    val player = PlaybackService.state.value
    val blend = PlaybackService.blendState.value
    return setOfNotNull(
        player.current?.ref, player.nextTrackPreview?.ref, player.queue.getOrNull(player.pos + 1)?.ref,
        blend.current?.from, blend.current?.to, blend.next?.from, blend.next?.to,
    )
}

@Composable
internal fun AudioStorageSection() {
    val context = LocalContext.current
    val app = context.applicationContext as SonarApp
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val files = remember(app) {
        AudioStorage(
            app.downloads.directory, app.waveCache.directory,
            File(app.cacheDir, BlendAnalysisHub.STITCH_DIR), ::playingFiles,
        )
    }
    val playing by remember {
        combine(PlaybackService.state, PlaybackService.blendState) { _, _ -> playingFiles() }.distinctUntilChanged()
    }.collectAsState(initial = playingFiles())
    val saved by app.downloads.downloaded.collectAsState()
    val pending by app.blendHub.stats.collectAsState()
    val wave by app.waveCache.downloaded.collectAsState()
    val tracks by app.trackCache.version.collectAsState()
    key(owner) { AudioStorageRows(files, owner, remember(playing, saved, pending, wave, tracks) { Any() },
        saved.size, app.trackCache.totalBytes) }
}

@Composable
internal fun AudioStorageRows(files: AudioStorage, owner: Long, revision: Any, count: Int, heardBytes: Long = 0) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<AudioStorage.Snapshot?>(null) }
    var report by remember { mutableStateOf<AudioStorage.Snapshot?>(null) }
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    fun available(snapshot: AudioStorage.Snapshot) = t("Освободится до {size}", mapOf("size" to size(snapshot.available)))
    LaunchedEffect(files, revision, reload) {
        report = withContext(Dispatchers.IO) { files.snapshot() }
    }
    val current = report
    SettingsSection(t("Хранилище"), footer = t("Из кэша сведения удалятся только неиспользуемые файлы. Скачанные треки останутся.")) {
        InfoRow(R.drawable.ic_storage, t("Занято"), current?.let { size(it.bytes + heardBytes) } ?: t("Загрузка…"))
        if (current != null) {
            RowDivider()
            InfoRow(R.drawable.ic_download, t("Скачанные треки"), StorageLogic.downloadedLine(count, current.downloadedBytes))
            RowDivider()
            InfoRow(R.drawable.ic_cloud_off, t("Временный кэш"), size(current.waveBytes + heardBytes))
            RowDivider()
            val note = if (current.available > 0) available(current) else if (current.blendBytes > 0) t("Все файлы сейчас используются") else null
            InfoRow(R.drawable.ic_storage, t("Подготовлено для сведения"), listOfNotNull(size(current.blendBytes), note).joinToString(" · "))
            RowDivider()
            if (current.available > 0) {
                ActionRow(t("Очистить {n}", mapOf("n" to size(current.available))),
                    onClick = { confirmation = current }, busy = busy, enabled = !busy, color = Theme.danger)
            } else ActionRow(t("Обновить"), onClick = { reload++ }, enabled = !busy)
        }
    }
    confirmation?.let { approved ->
        ConfirmDialog(
            title = t("Точно очистить?"), message = available(approved),
            confirmLabel = t("Очистить"), destructive = true, onDismiss = { confirmation = null },
            onConfirm = {
                confirmation = null
                busy = true
                scope.launch {
                    try {
                        val freed = withContext(Dispatchers.IO) {
                            files.clear(approved) { SonarApp.account.ownerGeneration.value == owner }
                        }
                        if (SonarApp.account.ownerGeneration.value == owner) {
                            toast(context, when (freed) {
                                null -> t("Состав кэша изменился. Проверь новый расчёт.")
                                0L -> t("Не удалось выполнить операцию")
                                else -> t("Освобождено {size}", mapOf("size" to size(freed)))
                            })
                        }
                    } finally {
                        busy = false
                        reload++
                    }
                }
            },
        )
    }
}
