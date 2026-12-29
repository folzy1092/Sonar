package com.folzy.sonar.features.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.folzy.sonar.features.offline.DownloadReport
import com.folzy.sonar.features.offline.downloadProblem
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.folzy.sonar.app.nav.HeaderActions
import com.folzy.sonar.app.nav.LocalHeaderSlot
import com.folzy.sonar.app.nav.LocalPinnedPlaylistControls
import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.features.settings.LibrarySwipeRow
import com.folzy.sonar.features.settings.ListContext
import com.folzy.sonar.features.settings.listSwipes
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.LocalLibraryDensity
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Страница списка треков: Любимые и свой плейлист. Порт `PlaylistScreen` iPhone (`ios/Sonar/Features/Library/PlaylistScreen.swift`):
// крупная обложка, название, «N треков, время», ряд «Слушать» + «Перемешать», строки треков. При назначенном удалении трек убирается свайпом
// с плашкой «Отменить» (в своём плейлисте то же — из меню трека). Порядок перетаскиванием, поиск внутри списка и «Скачать» — позже.

private const val UNDO_VISIBLE_MS = 5_000L
private val ListGap = Sp.s4

/** Плашка «Отменить» на экране списка, поставленная извне (лист «Найти дубли»): что сказать, сколько висит и что вернуть. */
class ListUndo(val text: String, val visibleMs: Long = UNDO_VISIBLE_MS, val onUndo: () -> Unit)

/**
 * @param art обложка: значок ♥ у Любимых или коллаж плейлиста.
 * @param actions кнопки справа от «Перемешать» (⋯ плейлиста); получают `showUndo` — поставить на экран плашку «Отменить».
 * @param onRemove убрать трек с места; вернуть, что убрано, для «Отменить» (`null` — не вышло).
 * @param removable свайп «убрать» у строк; у чужого плейлиста сервиса его нет.
 * @param removeInMenu «Удалить из плейлиста» в меню трека (свой плейлист); убирает так же, как свайп, с «Отменить».
 * @param placeholder вместо строк и «пусто»: каркас или ошибка, пока треки читаются (плейлист сервиса).
 * @param titleInHeader название уже в капсуле шапки (`capsuleTitle`): крупного заголовка в теле нет, как у обычных плейлистов iPhone.
 * @param headerMenu «⋯» списка: стоит справа в шапке страницы, не в ряду кнопок воспроизведения.
 * @param kicker строка между названием и числом треков (умный плейлист: «из Любимых · 2 условия»); `null` — нет.
 */
@Composable
fun TrackListScreen(
    tracks: List<Track>,
    title: String,
    subtitle: String,
    art: @Composable () -> Unit,
    empty: ListEmpty?,
    currentRef: String?,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int) -> Unit,
    onRemove: (index: Int, track: Track) -> UndoRemoval?,
    onUndo: (UndoRemoval) -> Unit,
    modifier: Modifier = Modifier,
    removable: Boolean = true,
    confirmFileDeletion: Boolean = false,
    removeInMenu: Boolean = false,
    placeholder: (@Composable () -> Unit)? = null,
    kicker: String? = null,
    showDownloads: Boolean = false,
    titleInHeader: Boolean = false,
    onQueueShown: ((List<Track>) -> Unit)? = null,
    headerMenu: (@Composable (showUndo: (ListUndo) -> Unit, repair: MenuItem?) -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    allowed: Set<Int>? = null,
    itemIds: List<String>? = null,
    valid: (() -> Boolean)? = null,
    downloadable: List<Track> = tracks,
    batchSource: DupesSource? = null,
    originAt: ((Int) -> PlaylistOrigin?)? = null,
    onPlayIndices: ((visible: List<Int>, index: Int, shuffle: Boolean) -> Unit)? = null,
    actions: @Composable RowScope.(showUndo: (ListUndo) -> Unit) -> Unit = {},
) {
    PageScrollEffects(listState, env)
    val swipes = listSwipes(ListContext.Library)
    // свечение сверху страницы едет вместе со списком: дальше первого элемента его на экране уже нет
    val headerSlot = LocalHeaderSlot.current
    val pinnedControls = LocalPinnedPlaylistControls.current
    LaunchedEffect(listState, headerSlot) {
        if (headerSlot == null) return@LaunchedEffect
        snapshotFlow { if (listState.firstVisibleItemIndex > 0) Int.MAX_VALUE / 2 else listState.firstVisibleItemScrollOffset }
            .collect { headerSlot.scroll = it }
    }
    var undo by remember { mutableStateOf<ListUndo?>(null) }
    val showRemoval = { removal: UndoRemoval? ->
        undo = removal?.let { ListUndo(t("Убрано из «{name}»", mapOf("name" to title))) { onUndo(it) } }
    }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var source by rememberSaveable { mutableStateOf(SourceFilter.All) }
    // что видно при поиске и фильтре сервиса: номера в полном списке (убирать и «Отменить» работают по ним)
    val needle = if (searching) query.trim() else ""
    val background = needle.isNotEmpty() && tracks.size >= 256
    var found by remember(tracks, needle, source) {
        mutableStateOf(if (background) null else TrackListLogic.view(tracks, needle, source))
    }
    if (background) LaunchedEffect(tracks, needle, source) {
        found = withContext(Dispatchers.Default) {
            val task = currentCoroutineContext()
            TrackListLogic.view(tracks, needle, source) { task.ensureActive() }
        }
    }
    val view = found.orEmpty()
    val following = com.folzy.sonar.features.settings.mobileFlag(com.folzy.sonar.features.settings.MobileOption.FOLLOW, true)
    val shown = remember(view, tracks) { view.map { tracks[it] } }
    val playableIndices = remember(view, allowed) { if (allowed == null) view else view.filter { it in allowed } }
    val playable = remember(playableIndices, tracks, shown) {
        if (playableIndices.size == shown.size) shown else playableIndices.map(tracks::get)
    }
    val filtering = view.size != tracks.size
    val keys = remember(shown, itemIds, view) {
        if (itemIds == null) TrackListLogic.keys(shown) else view.map { "item:" + itemIds[it] }
    }
    // Сначала считываем видимую строку при прежней высоте, затем одним кадром применяем выбор и позицию.
    val choice = LocalLibraryDensity.current.choice
    var rows by rememberSaveable { mutableStateOf(choice) }
    val minHeightPx = with(LocalDensity.current) { choice.rowHeight.roundToPx() }
    LaunchedEffect(choice, minHeightPx) {
        if (choice != rows) {
            val index = listState.firstVisibleItemIndex
            val key = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key
            val anchor = libraryAnchor(keys, key, listState.firstVisibleItemScrollOffset, minHeightPx, showDownloads)
            if (anchor != null) listState.requestScrollToItem(anchor.index, anchor.offset)
            rows = choice
        }
    }
    val find = if (tracks.isNotEmpty() && placeholder == null) {
        FindState(searching, query, source, { searching = !searching; if (!searching) query = "" }, { query = it }, { source = it })
    } else null
    val batchTools = if (showDownloads && batchSource != null)
        rememberBatchTools(batchSource, shown, playable, keys, valid) else null
    if (headerMenu != null || (pinnedControls && find != null)) {
        HeaderActions {
            if (pinnedControls && find != null) FindButtons(find)
            headerMenu?.invoke({ undo = it }, batchTools?.repair)
        }
    }
    Column(modifier.fillMaxSize()) {
        if (pinnedControls && find != null && find.searching) {
            LibrarySearchField(
                find.query, find.onQuery,
                Modifier.padding(horizontal = PageGutter).padding(bottom = Sp.s2),
                hint = t("Найти в списке"),
            )
        }
        Box(Modifier.weight(1f)) {
            LazyColumn(
                state = listState,
                modifier = env.modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
            ) {
                item(key = "header") {
                    val full = allowed == null && onQueueShown == null
                    val headerTracks = if (full) tracks else playable
                    ListHeader(
                        title, titleInHeader, subtitle, kicker, art, headerTracks,
                        onPlay = { mix ->
                            if (onPlayIndices != null) onPlayIndices(if (full) tracks.indices.toList() else view, 0, mix)
                            else onPlay(if (mix) headerTracks.shuffled() else headerTracks, 0)
                        },
                        limited = allowed != null && allowed.size < tracks.size && shown.isNotEmpty(),
                        actions = { bar ->
                            if (onQueueShown != null) {
                                CircleButton(
                                    icon = R.drawable.ic_queue,
                                    contentDescription = t("В очередь"),
                                    onClick = { if (playable.isNotEmpty()) onQueueShown(playable) },
                                    size = Ctl.l,
                                )
                            }
                            actions(bar)
                        },
                        showUndo = { undo = it },
                        find = if (pinnedControls) null else find,
                        modifier = Modifier.padding(horizontal = PageGutter),
                    )
                }
                if (showDownloads) item(key = "download-summary") {
                    DownloadReport(downloadable, Modifier.padding(horizontal = PageGutter), valid)
                    batchTools?.select?.let { onSelect ->
                        Column(Modifier.padding(horizontal = Sp.gutter)) { DialogButton(t("Выбрать треки"), onSelect) }
                    }
                }
                if (placeholder != null) {
                    item(key = "placeholder") { placeholder() }
                } else if (empty != null) {
                    item(key = "empty") { EmptyList(empty, Modifier.padding(horizontal = PageGutter)) }
                } else if (found == null) {
                    item(key = "finding") { SkeletonHost { TrackRowsSkeleton(Modifier.padding(horizontal = PageGutter), rows = 3) } }
                } else if (filtering && shown.isEmpty()) {
                    item(key = "nothing") {
                        Text(
                            text = t("Ничего не нашлось"),
                            style = TypeScale.small.style(),
                            color = Theme.textSecondary,
                            modifier = Modifier.padding(horizontal = PageGutter).padding(top = Sp.s6),
                        )
                    }
                } else {
                    item(key = "gap") { Box(Modifier.height(ListGap)) }
                    items(shown.size, key = { keys[it] }) { index ->
                        val track = shown[index]
                        val origin = view[index]
                        val locked = allowed != null && origin !in allowed
                        val row = @Composable {
                            TrackRow(
                                track,
                                onClick = {
                                    if (!locked) {
                                        val at = if (allowed == null) index else playableIndices.indexOf(origin)
                                        if (onPlayIndices != null) {
                                            if (following) onPlayIndices(view, at, false) else onPlayIndices(listOf(origin), 0, false)
                                        } else com.folzy.sonar.features.settings.MobilePlaybackRules.row(playable, at, following, onPlay)
                                    }
                                },
                                locked = locked,
                                valid = valid,
                                playlistOrigin = originAt?.let { resolve -> { resolve(origin) } },
                                playing = !locked && track.ref == currentRef,
                                libraryDensity = rows,
                                downloadError = if (showDownloads) downloadProblem(track.ref) else null,
                                onRemove = if (removeInMenu) ({ showRemoval(onRemove(origin, track)) }) else null,
                                modifier = Modifier.background(Theme.background).padding(horizontal = PageGutter),
                            )
                        }
                        var confirm by remember(track.ref, origin) { mutableStateOf(false) }
                        val remove: (() -> Unit)? = if (!removable) null else ({
                            if (confirmFileDeletion) confirm = true else showRemoval(onRemove(origin, track))
                        })
                        LibrarySwipeRow(swipes, track, origin, valid, locked,
                            originAt?.let { resolve -> { resolve(origin) } }, remove, row)
                        if (confirm && confirmFileDeletion && removable) {
                            com.folzy.sonar.ui.components.ConfirmDialog(
                                title = t("Удалить скачанное"), message = track.title,
                                confirmLabel = t("Удалить"), destructive = true,
                                onConfirm = {
                                    confirm = false
                                    if (valid?.invoke() != false) showRemoval(onRemove(origin, track))
                                },
                                onDismiss = { confirm = false },
                            )
                        }
                    }
                }
            }
            undo?.let { bar ->
                LaunchedEffect(bar) {
                    delay(bar.visibleMs)
                    undo = null
                }
                UndoBar(
                    text = bar.text,
                    onUndo = {
                        undo = null
                        bar.onUndo()
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = env.padding.calculateBottomPadding())
                        .padding(horizontal = PageGutter),
                )
            }
        }
    }
}

@Composable
private fun ListHeader(
    title: String,
    titleInHeader: Boolean,
    subtitle: String,
    kicker: String?,
    art: @Composable () -> Unit,
    tracks: List<Track>,
    onPlay: (shuffle: Boolean) -> Unit,
    limited: Boolean,
    actions: @Composable RowScope.(showUndo: (ListUndo) -> Unit) -> Unit,
    showUndo: (ListUndo) -> Unit,
    find: FindState?,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().padding(top = Sp.s5), contentAlignment = Alignment.Center) { art() }
        if (!titleInHeader) {
            Text(
                text = title,
                style = TypeScale.display.style(),
                color = Theme.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s5),
            )
        }
        if (kicker != null) {
            Text(
                text = kicker,
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s1),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = if (titleInHeader) Sp.s4 else Sp.s1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = subtitle,
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (find != null) FindButtons(find)
        }
        if (limited) {
            val cap = com.folzy.sonar.core.storage.FREE_PLAYLIST_ROWS
            val reason = if (tracks.isEmpty()) t("За лимитом этого плейлиста")
                else t("В этом плейлисте можно слушать первые {n} треков", mapOf("n" to cap.toString()))
            Text(reason, style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.padding(top = Sp.s2))
        }
        if (find != null && find.searching) {
            LibrarySearchField(find.query, find.onQuery, Modifier.padding(top = Sp.s3), hint = t("Найти в списке"))
        }
        Row(
            Modifier.fillMaxWidth().padding(top = Sp.s5),
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ListenCapsule(
                title = t("Слушать"),
                icon = R.drawable.ic_play_fill,
                onClick = { onPlay(false) },
                enabled = tracks.isNotEmpty(),
                modifier = Modifier.weight(1f),
            )
            CircleButton(
                icon = R.drawable.ic_shuffle,
                enabled = tracks.isNotEmpty(),
                contentDescription = t("Перемешать"),
                onClick = { if (tracks.isNotEmpty()) onPlay(true) },
                size = Ctl.l,
            )
            actions(showUndo)
        }
    }
}

/** Пусто: причина и что сделать. У Любимых — сердце у трека, у плейлиста — меню трека. */
@Composable
private fun EmptyList(kind: ListEmpty, modifier: Modifier = Modifier) {
    val (icon, text) = when (kind) {
        ListEmpty.Liked -> R.drawable.ic_heart to t("Нажми на сердце у трека — он появится здесь.")
        ListEmpty.Offline -> R.drawable.ic_cloud_off to t("Офлайн: здесь ничего нет")
        ListEmpty.Playlist -> R.drawable.ic_music to t("Добавляй треки через меню трека: «Добавить в плейлист».")
        ListEmpty.Service -> R.drawable.ic_music to t("В плейлисте пусто")
        ListEmpty.Downloaded -> R.drawable.ic_download to t("Скачанные треки играют без интернета. Скачать — в меню трека или плейлиста")
    }
    HintCard(icon, text, modifier.padding(top = Sp.s6))
}

/** Плашка над панелью: что случилось и одна кнопка — «Отменить» после удаления, «Открыть» после «Сохранить к себе». */
@Composable
internal fun UndoBar(text: String, onUndo: () -> Unit, modifier: Modifier = Modifier, actionLabel: String = t("Отменить")) {
    Row(
        modifier
            .fillMaxWidth()
            .height(Ctl.l)
            .background(Theme.raisedHigh, CircleShape)
            .padding(start = Sp.s4, end = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = TypeScale.small.style(),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(Modifier.height(Ctl.m).pressable(scale = 0.95f, onClick = onUndo).padding(horizontal = Sp.s3), contentAlignment = Alignment.Center) {
            Text(text = actionLabel, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accent, maxLines = 1)
        }
    }
}

/** Поиск по списку и фильтр по сервису: состояние живёт в экране списка. */
private class FindState(
    val searching: Boolean,
    val query: String,
    val source: SourceFilter,
    val onToggle: () -> Unit,
    val onQuery: (String) -> Unit,
    val onSource: (SourceFilter) -> Unit,
)

/** Фильтр по сервису и поиск: в закрепленной строке плейлиста или рядом со счетчиком у остальных списков. */
@Composable
private fun FindButtons(find: FindState) {
    var open by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(Sp.s1), verticalAlignment = Alignment.CenterVertically) {
        Box {
            Box(
                Modifier
                    .size(Ctl.m)
                    .pressable(scale = 0.9f, onClick = { open = true })
                    .semantics { contentDescription = t("Фильтр по сервису") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.ic_sort_lines),
                    contentDescription = null,
                    tint = if (find.source == SourceFilter.All) Theme.text else Theme.accent,
                    modifier = Modifier.size(24.dp),
                )
            }
            PopupMenu(
                expanded = open,
                onDismiss = { open = false },
                items = SourceFilter.entries.map { MenuItem(sourceTitle(it), onClick = { find.onSource(it) }, selected = it == find.source) },
            )
        }
        Box(
            Modifier
                .size(Ctl.m)
                .pressable(scale = 0.9f, onClick = find.onToggle)
                .semantics { contentDescription = if (find.searching) t("Закрыть") else t("Поиск в списке") },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(if (find.searching) R.drawable.ic_close else R.drawable.ic_search),
                contentDescription = null,
                tint = if (find.searching) Theme.accent else Theme.text,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
