package com.folzy.sonar.features.library

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.menus.ConvertSheet
import com.folzy.sonar.features.player.blend.SetBuilderSheet
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.theme.Ctl

// Точки входа «Конвертировать» (`ConvertSheet`), «Найти дубли» (`DupesSheet`) и «Экспорт» (`ExportSheet`) в меню списка — как на
// iPhone (`PlaylistScreen.swift`, `PlaylistSheet`): «Конвертировать» — для всего списка, у непустого (на iPhone пункт есть и у
// пустого, но кнопка поиска в листе там выключена — здесь пустой список пункта не получает); дубли — в Любимых и своих плейлистах, когда в списке есть что сравнивать (и не офлайн: список не правим); экспорт — в любом
// непустом списке (совместном, где ты участник, и офлайн тоже). В «⋯» своего плейлиста (`PlaylistMenu`) пункты встают в общий
// ряд, в остальные списки — отдельным «⋯» (`ListToolsMenu`).

/**
 * Какой лист открыт. Переживает пересоздание активности: пока открыт системный выбор места для экспорта, активность может
 * пересоздаться — без этого лист пропал бы, а результат выбора остался без получателя (пустой файл).
 */
@Stable
class ListToolsState(
    exporting: Boolean = false, finding: Boolean = false, converting: Boolean = false, building: Boolean = false,
) {
    var exporting by mutableStateOf(exporting)
    var finding by mutableStateOf(finding)
    var converting by mutableStateOf(converting)

    /** Поворот сохраняет сет в памяти приложения. После выгрузки процесса проверяем наличие треков. */
    var building by mutableStateOf(building)

    companion object {
        val Saver: Saver<ListToolsState, Any> = listSaver(
            save = { listOf(it.exporting, it.finding, it.converting, it.building) },
            restore = { ListToolsState(exporting = it[0], finding = it[1], converting = it[2], building = it.getOrNull(3) == true) },
        )
    }
}

@Composable
fun rememberListToolsState(): ListToolsState = rememberSaveable(saver = ListToolsState.Saver) { ListToolsState() }

/**
 * Пункты меню. [name] — название списка (подпись сета). [dupes] — где ищем дубли (`null` — нигде: «Найти дубли» не показываем).
 * «Собрать сет» («Кривая энергии», как `PlaylistScreen.swift`) — от двух треков: порядок по темпу, тональности и энергии.
 */
fun listToolsItems(state: ListToolsState, name: String, tracks: List<Track>, dupes: DupesSource?): List<MenuItem> = buildList {
    if (tracks.isNotEmpty()) add(MenuItem(t("Конвертировать"), onClick = { state.converting = true }))
    if (tracks.size >= 2) {
        add(MenuItem(t("Собрать сет"), onClick = {
            SonarApp.blendSets.start(tracks, name)
            state.building = true
        }))
    }
    if (dupes != null && tracks.size >= 2) add(MenuItem(t("Найти дубли"), onClick = { state.finding = true }))
    if (tracks.isNotEmpty()) add(MenuItem(t("Экспорт"), onClick = { state.exporting = true }))
}

/**
 * Листы, которые открывают пункты: ставится рядом с меню. [name] — название списка (оно же имя файла). [showUndo] — куда
 * отдать плашку «Отменить» после «Убрать отмеченные» (экран списка).
 */
@Composable
fun ListToolsSheets(state: ListToolsState, name: String, tracks: List<Track>, dupes: DupesSource?, showUndo: (ListUndo) -> Unit) {
    // искать дубли негде (офлайн, чужой список) — открытый лист, в том числе восстановленный, закрываем
    LaunchedEffect(dupes == null) { if (dupes == null) state.finding = false }
    if (state.finding && dupes != null) DupesSheet(dupes, name, onRemoved = showUndo, onDismiss = { state.finding = false })
    if (state.exporting) ExportSheet(name, tracks, onDismiss = { state.exporting = false })
    if (state.converting) ConvertListSheet(name, tracks, onDismiss = { state.converting = false })
    // сет собирается из списка по нажатию; без него (процесс пересоздан) лист не открываем — иначе он пустой
    val setTracks by SonarApp.blendSets.state.collectAsState()
    if (state.building && setTracks.tracks.isNotEmpty()) SetBuilderSheet(onDismiss = { state.building = false })
}

/** «Конвертировать» всего списка: ядро, Любимые и плеер — общие на приложение; тост — как у остальных листов списка. */
@Composable
private fun ConvertListSheet(name: String, tracks: List<Track>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val library = SonarApp.library
    ConvertSheet(
        title = name,
        tracks = tracks,
        core = SonarApp.music,
        isLiked = library::isLiked,
        onLike = { library.toggleLike(it) },
        onPlay = { found, via -> PlaybackService.commands.play(found, 0, via) },
        onSay = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
        onDismiss = onDismiss,
    )
}

/** Отдельное «⋯» списка (Любимые, плейлист сервиса, Скачанное); пусто — кнопки нет. [showUndo] нужен только там, где есть [dupes]. */
@Composable
fun ListToolsMenu(name: String, tracks: List<Track>, dupes: DupesSource?, showUndo: (ListUndo) -> Unit = {}) {
    val state = rememberListToolsState()
    var open by remember { mutableStateOf(false) }
    val items = listToolsItems(state, name, tracks, dupes)
    if (items.isEmpty() && !state.finding && !state.exporting && !state.converting && !state.building) return
    Box {
        CircleButton(R.drawable.ic_more_h, t("Ещё"), onClick = { open = true }, size = Ctl.l)
        PopupMenu(expanded = open, onDismiss = { open = false }, items = items)
    }
    ListToolsSheets(state, name, tracks, dupes, showUndo)
}
