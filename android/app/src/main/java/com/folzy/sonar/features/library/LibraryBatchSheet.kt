package com.folzy.sonar.features.library

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.BatchRow
import com.folzy.sonar.core.library.BatchStatus
import com.folzy.sonar.core.library.LibraryAction
import com.folzy.sonar.core.library.LibraryBatch
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.FallbackPlan
import com.folzy.sonar.core.storage.MOOD_KEYS
import com.folzy.sonar.ui.components.ChipPill
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

private data class BatchRequest(
    val owner: Long, val repair: Boolean, val tracks: List<Track>, val keys: List<String>, val offline: Boolean,
)

internal data class BatchToolsActions(val select: (() -> Unit)?, val repair: MenuItem?)

@Composable
internal fun rememberBatchTools(
    source: DupesSource, shown: List<Track>, admitted: List<Track>, keys: List<String>, valid: (() -> Boolean)?,
): BatchToolsActions {
    val owner = SonarApp.account.ownerGeneration.collectAsState().value
    val offline = OfflineFlag.state.collectAsState().value
    val marks = SonarApp.removedTracks.refs.collectAsState().value
    var request by remember(owner, source) { mutableStateOf<BatchRequest?>(null) }
    val missing = remember(marks, shown) { shown.filter { it.ref.startsWith("sc:") && it.ref in marks }.map { it.ref }.toSet() }
    val broken = remember(missing, admitted) { admitted.filter { it.ref in missing } }
    val latestCheck by rememberUpdatedState(valid)
    val latestTracks by rememberUpdatedState(admitted)
    val latestBroken by rememberUpdatedState(broken)
    val latestKeys by rememberUpdatedState(keys)
    fun begin(repair: Boolean) {
        if (owner != SonarApp.account.ownerGeneration.value || offline != OfflineFlag.isOn ||
            latestCheck?.invoke() == false || latestKeys != keys || latestTracks != admitted ||
            repair && (offline || broken.isEmpty() || latestBroken != broken ||
                !broken.all { SonarApp.removedTracks.isMarked(it.ref) })) return
        request = BatchRequest(owner, repair, if (repair) broken else admitted, keys, offline)
    }
    request?.let { start ->
        BatchSheet(start, current = {
            start.owner == SonarApp.account.ownerGeneration.value && start.offline == OfflineFlag.isOn &&
                latestCheck?.invoke() != false && latestKeys == start.keys &&
                (if (start.repair) latestBroken else latestTracks) == start.tracks &&
                (!start.repair || start.tracks.all { SonarApp.removedTracks.isMarked(it.ref) })
        }, dismiss = { request = null })
    }
    // Не загромождаем шапку списка. Ремонт доступен через существующее «⋯» с причиной блокировки.
    val repair = if (missing.isEmpty()) null else {
        val label = t("Недоступные ссылки: {n}", mapOf("n" to missing.size.toString()))
        val note = if (broken.isEmpty()) t("За лимитом этого плейлиста") else if (offline) t("Недоступно в офлайне") else null
        MenuItem(note?.let { "$label · $it" } ?: label, onClick = { begin(true) },
            enabled = note == null)
    }
    return BatchToolsActions(if (admitted.isNotEmpty()) ({ begin(false) }) else null, repair)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BatchSheet(start: BatchRequest, current: () -> Boolean, dismiss: () -> Unit) {
    val access = remember(start) { AppBatchAccess(start.owner) }
    val scope = rememberCoroutineScope()
    val initial = remember(start) { LibraryBatch.rows(start.tracks) }
    var chosen by remember(start) { mutableStateOf(if (start.repair) initial.map { it.track.ref }.toSet() else emptySet()) }
    var action by remember(start) { mutableStateOf<LibraryAction>(if (start.repair) LibraryAction.Repair else LibraryAction.Tag("run", true)) }
    var preview by remember(start) { mutableStateOf<List<BatchRow>?>(null) }
    var busy by remember(start) { mutableStateOf(false) }
    var changed by remember(start) { mutableStateOf(false) }
    var confirm by remember(start) { mutableStateOf(false) }
    val downloads = SonarApp.downloads
    val states = downloads.states.collectAsState().value
    val saved = downloads.downloaded.collectAsState().value
    val result = remember(preview, if (preview?.any { it.status == BatchStatus.Queued } == true) states else null, saved) {
        preview?.map { row ->
            if (row.status != BatchStatus.Queued) row else row.copy(status = when {
                downloads.isDownloaded(row.track.ref) -> BatchStatus.Done
                states[row.track.ref] is DownloadState.Failed -> BatchStatus.Failed
                downloads.isQueued(row.track.ref) -> BatchStatus.Queued
                else -> BatchStatus.Failed
            })
        }
    }
    fun run(apply: Boolean, retry: Boolean = false) {
        if (busy) return
        if (!current()) { changed = true; return }
        val snapshot = result ?: initial.filter { it.track.ref in chosen }
        val operation = action
        busy = true
        scope.launch {
            try {
                if (operation is LibraryAction.Local) withContext(Dispatchers.IO) { downloads.load() }
                val rows = snapshot.toMutableList()
                for ((index, row) in snapshot.withIndex()) {
                    if (retry && !row.status.retry || apply && row.status != BatchStatus.Ready) continue
                    if (!current()) { changed = true; break }
                    rows[index] = if (apply) {
                        val status = if (operation is LibraryAction.Local) withContext(Dispatchers.IO) {
                            LibraryBatch.apply(access, row, operation, current)
                        } else LibraryBatch.apply(access, row, operation, current)
                        row.copy(status = status)
                    } else LibraryBatch.preview(access, row, operation)
                    if (!current()) { changed = true; break }
                    if (index % 20 == 0 || operation == LibraryAction.Repair || operation is LibraryAction.Source) {
                        if (apply) preview = rows.toList()
                        yield()
                    }
                }
                preview = rows.toList()
            } finally { busy = false }
        }
    }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val edit = result == null
        val ready = result.orEmpty().count { it.status == BatchStatus.Ready }
        val done = result.orEmpty().count { it.status == BatchStatus.Done }
        val failed = result.orEmpty().count { it.status.retry }
        Column(Modifier.padding(horizontal = Sp.gutter), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Text(if (start.repair) t("Подобрать другой источник") else t("Изменить выбранные треки"),
                style = TypeScale.sub.style(), color = Theme.text)
            if (changed || !current()) {
                BatchNote(t("Данные изменились. Проверь список ещё раз."))
            } else if (busy) {
                BatchNote(t("Загрузка…"))
            } else if (edit) {
                if (start.repair) BatchNote(t("Ссылка останется прежней. Проверим новый источник при воспроизведении."))
                else BatchOptions(action, start.offline) { action = it }
                if (initial.any { it.count > 1 }) BatchNote(t("Повторы одной записи изменятся вместе."))
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    val all = chosen.size == initial.size
                    DialogButton(if (all) t("Снять выбор") else t("Выбрать все"), {
                        chosen = if (all) emptySet() else initial.map { it.track.ref }.toSet()
                    })
                    DialogButton(t("Проверить") + " · " + tracksCount(chosen.size), { run(false) }, enabled = chosen.isNotEmpty())
                }
            } else {
                BatchNote(action.label())
                BatchNote(t("К изменению: {n}", mapOf("n" to ready.toString())) + " · " +
                    t("Готово: {done} · Ошибок: {failed}", mapOf("done" to done.toString(), "failed" to failed.toString())))
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    if (ready > 0) DialogButton(t("Применить"), {
                        if (action == LibraryAction.Local(false)) confirm = true else run(true)
                    })
                    if (failed > 0) DialogButton(t("Повторить ошибки"), { run(false, true) })
                    DialogButton(t("Назад"), { preview = null })
                }
            }
            LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(vertical = Sp.s2)) {
                items(result ?: initial, key = { it.track.ref }) { row ->
                    val track = row.track
                    val checked = track.ref in chosen
                    val toggle = if (edit) Modifier.toggleable(checked, enabled = !busy, role = Role.Checkbox) {
                        chosen = if (it) chosen + track.ref else chosen - track.ref
                    } else Modifier
                    Row(Modifier.fillMaxWidth().then(toggle).padding(vertical = Sp.s2),
                        horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
                        CoverImage(track.coverUrl, 40.dp, 8.dp)
                        Column(Modifier.weight(1f)) {
                            Text(track.title + (if (row.count > 1) " ×" + row.count else ""), color = Theme.text, style = TypeScale.body.style())
                            BatchNote(track.artist + " · " + track.ref.substringBefore(':').uppercase())
                            if (!edit) BatchNote(row.resultText(action))
                        }
                        if (edit && checked) Icon(painterResource(R.drawable.ic_check), null, tint = Theme.accent)
                    }
                }
            }
        }
    }
    if (confirm) ConfirmDialog(t("Удалить из скачанного"), t("Без сети эти треки могут стать недоступны."),
        t("Удалить"), { confirm = false; run(true) }, { confirm = false }, destructive = true)
}

@Composable
private fun BatchNote(message: String) = Text(message, style = TypeScale.small.style(), color = Theme.textSecondary)

private fun LibraryAction.label() = when (this) {
    is LibraryAction.Tag -> (if (add) t("Добавить тег") else t("Снять тег")) + " · " + moodLabel(key)
    is LibraryAction.Source -> t("Играть из") + " · " + (target?.let { t(ServiceRegistry.info(it).name) } ?: t("Авто"))
    is LibraryAction.Local -> if (save) t("Скачать") else t("Удалить из скачанного")
    LibraryAction.Repair -> t("Подобрать другой источник")
}

private fun BatchRow.resultText(action: LibraryAction): String = when (status) {
    BatchStatus.Queued -> t("В очереди на скачивание")
    BatchStatus.Failed -> t("Не получилось")
    BatchStatus.Missing -> t("Нет подходящей записи")
    BatchStatus.Same -> t("Без изменений")
    BatchStatus.Changed -> t("Данные изменились. Проверь список ещё раз.")
    BatchStatus.Done, BatchStatus.Ready -> {
        val ok = if (status == BatchStatus.Done) t("Готово") + " · " else ""
        if (action is LibraryAction.Source || action == LibraryAction.Repair) {
            fun service(name: String) = ServiceRegistry.byKey(name)?.let { t(it.name) } ?: t("Авто")
            ok + service(before) + " → " + service(after)
        } else ok + action.label()
    }
}

@Composable
private fun BatchOptions(action: LibraryAction, offline: Boolean, choose: (LibraryAction) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val options = remember(offline) {
        buildList<LibraryAction> {
            addAll(MOOD_KEYS.map { LibraryAction.Tag(it, true) })
            addAll(MOOD_KEYS.map { LibraryAction.Tag(it, false) })
            if (!offline) {
                add(LibraryAction.Source(null))
                addAll(FallbackPlan.defaultOrder.map { LibraryAction.Source(it) })
                add(LibraryAction.Local(true))
                add(LibraryAction.Local(false))
            }
        }
    }
    Box {
        ChipPill(action.label(), true, { expanded = true })
        PopupMenu(expanded, { expanded = false }, options.map { variant ->
            MenuItem(variant.label(), { expanded = false; choose(variant) }, selected = variant == action)
        })
    }
}
