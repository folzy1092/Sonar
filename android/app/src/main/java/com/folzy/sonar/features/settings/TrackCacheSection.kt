package com.folzy.sonar.features.settings

import android.content.Context
import android.text.format.Formatter
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.storage.TrackCache
import com.folzy.sonar.core.storage.TrackCachePolicy
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TrackCacheSection() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    val cache = SonarApp.trackCache
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val enabled = observe(TrackCachePolicy.ENABLED) { it.getBoolean(TrackCachePolicy.ENABLED, false) }
    val limit = observe(TrackCachePolicy.LIMIT) { it.getInt(TrackCachePolicy.LIMIT, TrackCachePolicy.DEFAULT_MB) }
    val version by cache.version.collectAsState()
    val playing by remember {
        combine(PlaybackService.state, PlaybackService.blendState) { _, _ -> playingFiles() }.distinctUntilChanged()
    }.collectAsState(initial = playingFiles())
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var report by remember(owner) { mutableStateOf<TrackCache.Snapshot?>(null) }
    var confirmation by remember(owner) { mutableStateOf<TrackCache.Snapshot?>(null) }
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    LaunchedEffect(version, owner, playing, reload) {
        report = withContext(Dispatchers.IO) { cache.load(); cache.snapshot() }
    }
    val current = report
    SettingsSection(t("Временный кэш"), footer = t("Сверх лимита удаляются давно не игравшие")) {
        ToggleRow(
            icon = R.drawable.ic_cloud_off, title = t("Кеширование треков"),
            subtitle = t("По безлимитному Wi-Fi сохранять MP3 и FLAC после 90 % трека, если сервис разрешает. Без повторной загрузки."),
            checked = enabled, onChange = {
                prefs.edit().putBoolean(TrackCachePolicy.ENABLED, it).apply()
                cache.maintain()
            },
        )
        RowDivider()
        InfoRow(R.drawable.ic_storage, t("Размер кэша треков"),
            current?.let { StorageLogic.downloadedLine(it.count, it.bytes) } ?: t("Загрузка…"))
        Segments(TrackCachePolicy.limits.map { mb ->
            mb to if (mb < 1024) t("{n} МБ", mapOf("n" to mb.toString())) else StorageLogic.limitTitle(mb / 1024)
        }, limit, { mb ->
            prefs.edit().putInt(TrackCachePolicy.LIMIT, mb).apply()
            cache.maintain()
        })
        if (current != null && current.bytes > 0L) {
            RowDivider()
            if (current.available > 0L) ActionRow(t("Очистить {n}", mapOf("n" to size(current.available))),
                onClick = { confirmation = current }, busy = busy, enabled = !busy, color = Theme.danger)
            else InfoRow(R.drawable.ic_storage, t("Очистка кеша"), t("Все файлы сейчас используются"))
        }
    }
    confirmation?.let { approved ->
        ConfirmDialog(
            title = t("Точно очистить?"), message = t("Освободится до {size}", mapOf("size" to size(approved.available))),
            confirmLabel = t("Очистить"), destructive = true, onDismiss = { confirmation = null },
            onConfirm = {
                confirmation = null
                busy = true
                scope.launch {
                    try {
                        val freed = withContext(Dispatchers.IO) { cache.clear(approved) }
                        if (SonarApp.account.ownerGeneration.value == owner) toast(context, when (freed) {
                            null -> t("Состав кэша изменился. Проверь новый расчёт.")
                            0L -> t("Не удалось выполнить операцию")
                            else -> t("Освобождено {size}", mapOf("size" to size(freed)))
                        })
                    } finally {
                        busy = false
                        reload++
                    }
                }
            },
        )
    }
}
