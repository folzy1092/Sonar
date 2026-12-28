package com.folzy.sonar.features.library

import com.folzy.sonar.playback.blend.SetList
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
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.features.menus.ConvertSheet
import com.folzy.sonar.features.player.blend.SetBuilderSheet
import com.folzy.sonar.playback.PlayerController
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
    // Сравнение относится к живой сессии и не восстанавливается из сохранённого состояния.
    internal var comparing by mutableStateOf<Pair<DupesSource, Long>?>(null)
    internal var choosingDensity by mutableStateOf(false)

    /** Флаг без связи с живым сборщиком не восстанавливает пустой лист. */
    var building by mutableStateOf(building)

    internal var session by mutableStateOf<String?>(null)
        private set

    internal fun showSet(active: String?) {
        session = active
        building = active != null
    }

    companion object {
        val Saver = sessionSaver { SonarApp.blendSets.state.value.session }

        internal fun sessionSaver(active: () -> String?): Saver<ListToolsState, Any> = listSaver(
            save = { state ->
                listOf(
                    state.exporting, state.finding, state.converting,
                    if (state.building) state.session.orEmpty() else "", state.choosingDensity,
                )
            },
            restore = { values ->
                val ticket = (values.getOrNull(3) as? String)?.takeIf { it.isNotEmpty() && it == active() }
                ListToolsState(exporting = values[0] == true, finding = values[1] == true, converting = values[2] == true)
                    .apply {
                        showSet(ticket)
                        choosingDensity = values.getOrNull(4) == true
                    }
            },
        )
    }
}

@Composable
fun rememberListToolsState(): ListToolsState = rememberSaveable(saver = ListToolsState.Saver) { ListToolsState() }

/**
 * Пункты меню. [name] — название списка (подпись сета). [dupes] — где ищем дубли (`null` — нигде: «Найти дубли» не показываем).
 * «Собрать сет» («Кривая энергии», как `PlaylistScreen.swift`) — от двух треков: порядок по темпу, тональности и энергии.
 */
fun listToolsItems(
    state: ListToolsState, name: String, tracks: List<Track>, dupes: DupesSource?, ownerGeneration: Long = 0,
    setTracks: List<Track> = tracks,
    playable: List<Track> = tracks,
    valid: () -> Boolean = { true },
    setList: SetList? = null,
): List<MenuItem> = buildList {
    if (playable.isNotEmpty()) add(MenuItem(t("Конвертировать"), onClick = { if (valid()) state.converting = true }))
    if (setTracks.size >= 2) {
        add(MenuItem(t("Собрать сет"), onClick = {
            if (ownerGeneration == SonarApp.account.ownerGeneration.value && valid()) {
                SonarApp.blendSets.start(setTracks, name, ownerGeneration, setList)
                state.showSet(SonarApp.blendSets.state.value.session)
            }
        }))
    }
    if (dupes != null) add(MenuItem(t("Сравнить плейлисты"), onClick = { state.comparing = dupes to ownerGeneration }))
    if (dupes != null && tracks.size >= 2) add(MenuItem(t("Найти дубли"), onClick = { state.finding = true }))
    if (tracks.isNotEmpty()) {
        add(MenuItem(t("Экспорт"), onClick = { state.exporting = true }))
        add(MenuItem(t("Плотность списка"), onClick = { state.choosingDensity = true }))
    }
}

/**
 * Листы, которые открывают пункты: ставится рядом с меню. [name] — название списка (оно же имя файла). [showUndo] — куда
 * отдать плашку «Отменить» после «Убрать отмеченные» (экран списка).
 */
@Composable
fun ListToolsSheets(
    state: ListToolsState, name: String, tracks: List<Track>, dupes: DupesSource?, showUndo: (ListUndo) -> Unit,
    setTracks: List<Track> = tracks,
    playable: List<Track> = tracks,
    valid: (() -> Boolean)? = null,
    remove: ((List<PlaylistSpot>) -> List<PlaylistSpot>)? = null,
    setList: SetList? = null,
) {
    // искать дубли негде (офлайн, чужой список) — открытый лист, в том числе восстановленный, закрываем
    LaunchedEffect(dupes == null) { if (dupes == null) state.finding = false }
    state.comparing?.let { (source, generation) ->
        if (source == dupes) {
            PlaylistCompareSheet(source, generation) { state.comparing = null }
        } else {
            LaunchedEffect(source, dupes) { state.comparing = null }
        }
    }
    if (state.finding && dupes != null) androidx.compose.runtime.key(remove) {
        DupesSheet(dupes, name, onRemoved = showUndo, onDismiss = { state.finding = false }, removeChecked = remove)
    }
    if (state.exporting) ExportSheet(name, tracks, onDismiss = { state.exporting = false })
    if (state.converting) androidx.compose.runtime.key(valid) {
        ConvertListSheet(name, playable, valid, onDismiss = { state.converting = false })
    }
    if (state.choosingDensity) LibraryDensitySheet { state.choosingDensity = false }
    val session = state.session
    if (state.building && session != null) {
        SetBuilderSheet(
            session, source = {
                if (setList != SonarApp.blendSets.state.value.sourceList) emptyList()
                else if (valid != null) {
                    if (valid()) setTracks else emptyList()
                } else when (dupes) {
                    is DupesSource.Playlist -> SonarApp.playlists.playlist(dupes.id)?.tracks.orEmpty()
                    DupesSource.Liked -> SonarApp.library.liked.value
                    null -> setTracks
                }
            },
            onDismiss = { if (session == state.session) state.showSet(null) },
        )
    }
}

/** «Конвертировать» всего списка: ядро, Любимые и плеер — общие на приложение; тост — как у остальных листов списка. */
@Composable
private fun ConvertListSheet(name: String, tracks: List<Track>, valid: (() -> Boolean)?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val library = SonarApp.library
    ConvertSheet(
        title = name,
        tracks = tracks,
        core = SonarApp.music,
        isLiked = library::isLiked,
        onLike = { if (valid?.invoke() != false) library.addLikes(it) else null },
        onPlay = { found, via -> if (valid?.invoke() != false) PlayerController.playFromSheet(found, 0, via) },
        onSay = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
        onDismiss = onDismiss,
    )
}

/** Отдельное «⋯» списка (Любимые, плейлист сервиса, Скачанное); пусто — кнопки нет. [showUndo] нужен только там, где есть [dupes]. */
@Composable
fun ListToolsMenu(
    name: String, tracks: List<Track>, dupes: DupesSource?, showUndo: (ListUndo) -> Unit = {},
    setTracks: List<Track> = tracks,
    playable: List<Track> = tracks,
    valid: (() -> Boolean)? = null,
    remove: ((List<PlaylistSpot>) -> List<PlaylistSpot>)? = null,
    setList: SetList? = null,
) {
    val state = rememberListToolsState()
    var open by remember { mutableStateOf(false) }
    val owner = SonarApp.account.ownerGeneration.collectAsState().value
    val items = listToolsItems(state, name, tracks, dupes, owner, setTracks, playable, valid ?: { true }, setList)
    if (items.isEmpty() && !state.finding && !state.exporting && !state.converting && !state.building && !state.choosingDensity) return
    Box {
        CircleButton(R.drawable.ic_more_h, t("Ещё"), onClick = { open = true }, size = Ctl.l)
        PopupMenu(expanded = open, onDismiss = { open = false }, items = items)
    }
    ListToolsSheets(state, name, tracks, dupes, showUndo, setTracks, playable, valid, remove, setList)
}
