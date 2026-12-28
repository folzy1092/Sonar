package com.folzy.sonar.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.folzy.sonar.ui.components.CoverLoader
import com.folzy.sonar.ui.components.CoverLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.downloads.LikedAutoDownload
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.offline.DownloadClearLogic
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme

// Профиль → «Хранилище» (`StorageSettingsView.swift` iPhone, раздел «Скачанные» и «Волна без сети»): сколько занято
// скачанным, «Только по Wi‑Fi», автоскачивание Любимых с лимитом, удаление и дисковый кэш обложек Coil.

/** Ссылка из настроек на экран «Хранилище»: справа — сколько занято скачанным. */
@Composable
internal fun StorageLinkRow(onClick: () -> Unit) {
    val downloaded by SonarApp.downloads.downloaded.collectAsState()
    val bytes = remember(downloaded) { SonarApp.downloads.totalBytes }
    LinkRow(
        icon = R.drawable.ic_storage,
        title = t("Хранилище"),
        value = if (downloaded.isEmpty()) null else DownloadPlan.bytesText(bytes),
        onClick = onClick,
    )
}

/** Блок «Сеть» в «Общих»: офлайн-режим и плашка «Сеть пропала». */
@Composable
internal fun NetworkSection() {
    val prefs = rememberOfflinePrefs()
    val offline by SonarApp.offline.state.collectAsState()
    val blocked by OfflineFlag.blockedState.collectAsState()
    val footer = StorageLogic.offlineFooter(
        isOn = offline,
        available = if (offline) SonarApp.offline.availableTracks.size else 0,
        blocked = blocked,
    )
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var diagnosis by remember(offline) { mutableStateOf<String?>(null) }
    SettingsSection(title = t("Сеть"), footer = listOfNotNull(footer, diagnosis?.let { t(it) }).joinToString("\n").takeIf { it.isNotBlank() }) {
        ToggleRow(
            icon = R.drawable.ic_cloud_off,
            title = t("Офлайн-режим"),
            subtitle = t("Sonar не выходит в интернет и показывает только скачанные треки и временный кэш. Для роуминга и слабой сети"),
            checked = offline,
            onChange = { SonarApp.offline.set(it) },
        )
        RowDivider()
        ToggleRow(
            icon = R.drawable.ic_bell,
            title = t("Предлагать офлайн-режим"),
            subtitle = t("Пропала сеть: одна плашка с кнопкой. Сам режим не включается"),
            checked = prefs.offlineSuggest,
            onChange = prefs::changeOfflineSuggest,
        )
        RowDivider()
        ActionRow(title = t("Проверить подключение"), enabled = !offline && !checking, busy = checking, onClick = {
            if (!offline && !checking) {
                checking = true
                diagnosis = null
                scope.launch { try { diagnosis = SonarApp.networkCheck.run() } finally { checking = false } }
            }
        })
    }
}

@Composable
private fun rememberOfflinePrefs(): OfflinePrefs {
    val context = LocalContext.current
    return remember(context) { OfflinePrefs.of(context) }
}

@Composable
fun StorageScreen(contentPadding: PaddingValues, modifier: Modifier = Modifier, section: Int = 0) {
    val context = LocalContext.current
    val prefs = rememberOfflinePrefs()
    val store = SonarApp.downloads
    val downloaded by store.downloaded.collectAsState()
    val states by store.states.collectAsState()
    val paused by store.paused.collectAsState()
    val liked by SonarApp.library.liked.collectAsState()
    var confirmClear by remember { mutableStateOf(false) }
    var likedBatch by remember { mutableStateOf<DownloadPlan.Batch?>(null) }
    val direction = LocalLayoutDirection.current
    val bytes = remember(downloaded) { store.totalBytes }
    val appContext = context.applicationContext as SonarApp

    fun enableLiked() {
        prefs.changeAutoDownloadLiked(true)
        LikedAutoDownload.fill(liked, store, appContext.downloadSettings, appContext.networkStatus.isUnmetered)
    }

    LazyColumn(
        state = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = section),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter + contentPadding.calculateStartPadding(direction),
            end = Theme.gutter + contentPadding.calculateEndPadding(direction),
            top = Sp.s2 + contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        item("audio-usage") { AudioStorageSection() }
        item {
            SettingsSection(
                title = t("Скачанные"),
                footer = t("Играют без сети. Удалить отдельный трек можно в его меню."),
            ) {
                ToggleRow(
                    icon = R.drawable.ic_cellphone,
                    title = t("Только по Wi‑Fi"),
                    subtitle = t("По сотовой сети загрузки ждут Wi‑Fi"),
                    checked = prefs.wifiOnly,
                    onChange = {
                        prefs.changeWifiOnly(it)
                        when (StorageLogic.wifiOnlyAction(it, appContext.networkStatus.isUnmetered)) {
                            StorageLogic.WifiOnlyAction.Interrupt -> store.interruptAll()
                            StorageLogic.WifiOnlyAction.Resume -> store.resume()
                        }
                    },
                )
                RowDivider()
                ToggleRow(
                    icon = R.drawable.ic_heart,
                    title = t("Скачивать Любимые"),
                    subtitle = t("Лайкнутые треки сами скачиваются на этот телефон по Wi‑Fi, пока не упрутся в лимит"),
                    checked = prefs.autoDownloadLiked,
                    onChange = { on ->
                        if (!on) {
                            prefs.changeAutoDownloadLiked(false)
                            return@ToggleRow
                        }
                        val missing = LikedAutoDownload.missing(liked, store)
                        if (missing.isEmpty()) enableLiked()
                        else likedBatch = DownloadPlan.Batch(missing, appContext.downloadSettings.quality, free = null)
                    },
                )
                if (prefs.autoDownloadLiked) {
                    RowDivider()
                    InfoRow(R.drawable.ic_storage, t("Лимит для Любимых"), t("Сколько места на диске могут занять скачанные треки"))
                    Segments(
                        options = DownloadPlan.limitOptions.map { it to StorageLogic.limitTitle(it) },
                        selected = StorageLogic.nearestLimit(prefs.limitGB, DownloadPlan.limitOptions),
                        onSelect = {
                            prefs.changeLimitGB(it)
                            LikedAutoDownload.fill(liked, store, appContext.downloadSettings, appContext.networkStatus.isUnmetered)
                        },
                    )
                }
                RowDivider()
                TravelSetRow()
                if (paused || states.values.any { it !is com.folzy.sonar.core.downloads.DownloadState.Failed }) {
                    RowDivider()
                    ActionRow(
                        title = t("В очереди на скачивание") + " · " + if (paused) t("Продолжить") else t("Пауза"),
                        onClick = { store.pauseByUser(!paused) },
                    )
                }
                RowDivider()
                ActionRow(
                    title = t("Удалить все скачанные"),
                    onClick = { confirmClear = true },
                    enabled = downloaded.isNotEmpty() || states.isNotEmpty(),
                    color = Theme.danger,
                )
            }
        }
        item("cover-cache") { CoverStorageSection() }
        item("track-cache") { TrackCacheSection() }
    }

    if (confirmClear) {
        ConfirmDialog(
            title = t("Удалить все скачанные"),
            message = DownloadClearLogic.clearMessage(downloaded.size, bytes, hasQueue = states.isNotEmpty()),
            confirmLabel = t("Удалить"),
            destructive = true,
            onConfirm = {
                confirmClear = false
                store.removeAll()
                toast(context, t("Скачанное удалено"))
            },
            onDismiss = { confirmClear = false },
        )
    }
    likedBatch?.let { batch ->
        ConfirmDialog(
            title = t("Скачивать Любимые?"),
            message = DownloadClearLogic.likedConfirmMessage(batch, StorageLogic.nearestLimit(prefs.limitGB, DownloadPlan.limitOptions)),
            confirmLabel = t("Включить"),
            onConfirm = {
                likedBatch = null
                enableLiked()
            },
            onDismiss = { likedBatch = null },
        )
    }
}

@Composable
internal fun QueueOfflineWaveSection() {
    val prefs = rememberOfflinePrefs()
    SettingsSection(
        title = t("Sonar Mix"),
        footer = t("Без сети волна играет то, что успела подкачать: на Wi‑Fi следующие 15 треков сохраняются на телефон. Сыгранное удаляется само."),
    ) {
        ToggleRow(
            icon = R.drawable.ic_cloud_off,
            title = t("Волна без сети"),
            subtitle = t("Подкачивать следующие треки волны на Wi‑Fi"),
            checked = prefs.waveOffline,
            onChange = prefs::changeWaveOffline,
        )
    }
}

@Composable
private fun CoverStorageSection() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var limit by remember { mutableStateOf(CoverLoader.limit(context)) }
    var size by remember { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }

    suspend fun refresh(newLimit: Int = limit, clear: Boolean = false) {
        if (busy) return
        busy = true
        try {
            val result = withContext(Dispatchers.IO) {
                val disk = CoverLoader.disk(context)
                if (clear) disk.clear()
                withTimeoutOrNull(10_000L) {
                    disk.resize(CoverLimits.bytes(newLimit))
                    val used = disk.size
                    if (newLimit != limit) {
                        context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                            .edit().putInt(CoverLimits.KEY, newLimit).apply()
                    }
                    used
                }
            }
            if (result == null) toast(context, t("Не удалось выполнить операцию"))
            else {
                size = result
                limit = newLimit
            }
        } catch (_: java.io.IOException) {
            toast(context, t("Не удалось выполнить операцию"))
        } finally { busy = false }
    }
    androidx.compose.runtime.LaunchedEffect(context) { refresh() }
    SettingsSection(t("Обложки")) {
        InfoRow(R.drawable.ic_pic, t("Размер кэша обложек"),
            size?.let { android.text.format.Formatter.formatFileSize(context, it) } ?: t(if (busy) "Загрузка…" else "Не удалось проверить"))
        Segments(CoverLimits.choices.map { mb ->
            mb to if (mb < 1024) t("{n} МБ", mapOf("n" to mb.toString())) else t("{n} ГБ", mapOf("n" to "1"))
        }, limit, { mb -> if (mb != limit) scope.launch { refresh(mb) } },
            disabled = if (busy) CoverLimits.choices.toSet() else emptySet())
        RowDivider()
        if ((size ?: 0L) > 0L) ActionRow(t("Очистить"), { confirm = true }, color = Theme.danger, enabled = !busy)
        else ActionRow(t("Обновить"), { scope.launch { refresh() } }, enabled = !busy)
    }
    if (confirm) ConfirmDialog(
        title = t("Точно очистить?"), message = t("Обложки"), confirmLabel = t("Очистить"), destructive = true,
        onDismiss = { confirm = false }, onConfirm = {
            confirm = false
            scope.launch { refresh(clear = true) }
        })
}
