package com.folzy.sonar.features.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.TravelPlaylists
import com.folzy.sonar.features.offline.rememberDownloadSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.storage.TravelSet
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.playback.wave.MyWave
import com.folzy.sonar.playback.wave.SonarWaveInputs
import com.folzy.sonar.playback.wave.SonarWaveSource
import com.folzy.sonar.playback.wave.WaveStore
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

// «Набор в дорогу» в «Хранилище» (`travelRow` в `StorageSettingsView.swift` iPhone, ПК — `Storage.svelte`): четыре кнопки
// «1 ч · 2 ч · 4 ч · 8 ч». Нажал — отдельная волна Sonar Mix (плеер не трогаем) и Любимые чередой набирают столько часов, сколько
// выбрано, и встают в очередь загрузок. Правила набора — `core/storage/TravelSet.kt`. В офлайне кнопки погашены.

private val ChipHeight = 34.dp
private const val DISABLED_ALPHA = 0.8f

@Composable
internal fun TravelSetRow() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val offline by SonarApp.offline.state.collectAsState()
    var packing by remember { mutableStateOf(false) }
    val enabled = !packing && !offline

    fun pack(hours: Int) {
        packing = true
        scope.launch {
            try {
                toast(context, packToast(hours, context))
            } finally {
                packing = false
            }
        }
    }

    Column {
        InfoRow(
            icon = R.drawable.ic_headphone,
            title = t("Набор в дорогу"),
            subtitle = t("Скачать заранее музыку на поездку: половина из Sonar Mix, половина из Любимых"),
        )
        Row(
            Modifier.fillMaxWidth().padding(start = Sp.s4, end = Sp.s4, bottom = Sp.s3),
            horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            TravelSet.hours.forEach { hours ->
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = ChipHeight)
                        .clip(CircleShape)
                        .background(Theme.raised.copy(alpha = DISABLED_ALPHA), CircleShape)
                        .pressable(scale = 0.94f, enabled = enabled) { pack(hours) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        t("{n} ч", mapOf("n" to hours.toString())),
                        style = TypeScale.small.style(FontWeight.SemiBold),
                        color = if (enabled) Theme.text else Theme.textTertiary,
                        maxLines = 1,
                    )
                }
            }
        }
        val owner by SonarApp.account.ownerGeneration.collectAsState()
        key(owner) { PlaylistPack(owner, offline) }
    }
}

/** Собрать набор на [hours] часов, поставить в очередь и вернуть текст для тоста. */
private suspend fun packToast(hours: Int, context: android.content.Context): String {
    val store = SonarApp.downloads
    val mode = WaveStore.storedMode(context)
    val wave = MyWave(SonarWaveSource(), SonarWaveInputs()) // подбор впрок — это не выдача волны
    val plan = TravelSet.plan(
        hours = hours,
        wave = { wanted -> TravelSet.collectWave(wanted, start = { wave.start(null, mode) }, more = { wave.more() }) },
        liked = SonarApp.library.liked.value,
        have = TravelSet.haveRefs(store.downloaded.value, store.states.value),
    )
    return when (plan) {
        TravelSet.Plan.NothingToPack -> t("Собрать нечего: Sonar Mix не ответил, Любимых нет")
        TravelSet.Plan.AllDownloaded -> t("Всё подходящее уже скачано")
        is TravelSet.Plan.Pack -> {
            store.download(plan.tracks)
            t(
                "Качаю {n}, примерно {h} ч музыки",
                mapOf("n" to tracksCount(plan.tracks.size), "h" to TravelSet.hoursText(plan.hours)),
            )
        }
    }
}

@Composable
internal fun PlaylistPack(
    owner: Long,
    offline: Boolean,
    store: DownloadStore = SonarApp.downloads,
    playlists: PlaylistStore = SonarApp.playlists,
) {
    var open by remember { mutableStateOf(false) }
    ActionRow(t(if (open) "Закрыть" else "Выбрать плейлисты"), onClick = { open = !open })
    if (!open) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = rememberDownloadSettings()
    val all by playlists.playlists.collectAsState()
    val lists = remember(all) { all.filter { !it.hidden && it.tracks.isNotEmpty() } }
    var ids by remember { mutableStateOf(emptySet<String>()) }
    val selected = remember(lists, ids) { lists.filter { it.id in ids } }
    var revision by remember { mutableStateOf(0) }
    var preview by remember(selected, revision) { mutableStateOf<TravelPlaylists?>(null) }
    var error by remember(selected, revision) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    suspend fun estimate(): TravelPlaylists = withContext(Dispatchers.IO) {
        store.load()
        TravelPlaylists.estimate(owner, selected, settings.quality, DownloadPlan.freeBytes(store.directory),
            have = { store.isQueued(it) || store.localFile(it) != null },
            hasCover = { store.localCover(it)?.let { file -> file.isFile && file.length() > 0 } == true },
            hasLyrics = SonarApp.lyrics::hasLocalText)
    }

    LaunchedEffect(selected, revision) {
        if (selected.isNotEmpty()) {
            try {
                preview = estimate()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = t("Не удалось рассчитать размер загрузки")
            }
        }
    }
    InfoRow(R.drawable.ic_list_check, t("Плейлисты в дорогу"),
        if (lists.isEmpty()) t("Своих плейлистов пока нет")
        else t("Выбери списки для оценки. Загрузка начнётся после подтверждения."))
    for (list in lists) {
        ToggleRow(R.drawable.ic_list_check, list.name, tracksCount(list.tracks.size), list.id in ids, { on ->
            if (!saving) ids = if (on) ids + list.id else ids - list.id
        })
    }
    val plan = preview
    when {
        error != null -> {
            InfoRow(R.drawable.ic_download, error.orEmpty(), null)
            ActionRow(t("Повторить"), onClick = { revision++ })
        }
        selected.isEmpty() -> Unit
        plan == null -> InfoRow(R.drawable.ic_download, t("Загрузка…"), null)
        plan.pending.isEmpty() -> InfoRow(R.drawable.ic_download, t("Нечего скачивать"), null)
        else -> {
            val missing = t("Не хватает обложек: {covers}. Текстов: {lyrics}",
                mapOf("covers" to plan.covers.toString(), "lyrics" to plan.lyrics.toString()))
            val reason = when {
                !plan.batch.fits -> t("Не хватает места для загрузки")
                offline -> t("Нет доступа к сети: включён офлайн-режим")
                else -> null
            }
            InfoRow(R.drawable.ic_download, t("Оценка загрузки"), listOfNotNull(plan.batch.summary, missing, reason).joinToString("\n"))
            ActionRow(t("Скачать"), enabled = !saving && reason == null, busy = saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        val now = estimate()
                        val count = withContext(Dispatchers.IO) {
                            SonarApp.account.withCurrentOwner(owner) {
                                val current = playlists.playlists.value.filter { !it.hidden && it.id in ids }
                                if (current != plan.source || !plan.accepts(now) || settings.quality != plan.quality) null
                                else store.enqueueReviewed(now.pending)
                            }?.also { if (it > 0) store.resume() }
                        }
                        if (count != null && count > 0) {
                            toast(context, t("Скачивание: {n}", mapOf("n" to tracksCount(count))))
                            open = false
                        } else {
                            error = t("Список или настройки изменились. Проверь оценку ещё раз.")
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        error = t("Не удалось рассчитать размер загрузки")
                    } finally {
                        saving = false
                    }
                }
            })
        }
    }
}
