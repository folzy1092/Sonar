package com.folzy.sonar.features.library

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.DupeItem
import com.folzy.sonar.core.library.DupeKeepReason
import com.folzy.sonar.core.library.DupePick
import com.folzy.sonar.core.library.DupeReason
import com.folzy.sonar.core.library.DupeRemoval
import com.folzy.sonar.core.library.DupeSpotGroup
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

// «Найти дубли» своего плейлиста или Любимых — порт `DupesSheet` iPhone (`ios/Sonar/Features/Library/DupesSheet.swift`; на ПК —
// `DupesPage.svelte`): группы, в каждой отмечены все копии кроме первой; тап по строке снимает / ставит отметку, «Только этот»
// оставляет одну; «Убрать отмеченные» убирает по местам и закрывает лист, а плашка «Отменить» (8 с) встаёт на экране списка и
// возвращает убранное на те же места (так и на iPhone — подтверждения нет, есть «Отменить»). Ищет без сети, по сохранённым
// данным (`DupeFinder`).

private val CheckboxSide = 22.dp
private val CheckSide = 13.dp
private val CoverSide = 44.dp
private val CoverRadius = 8.dp
private val GroupRadius = 16.dp
private val BarHeight = 50.dp
private val SpinnerSide = 28.dp
private val TrashSide = 18.dp
private val CheckboxRadius = 6.dp
private val CheckboxBorder = 1.5.dp
private val GroupPadding = 6.dp
private val RowPaddingVertical = 5.dp
private val TextGap = 2.dp
private val EmptyGap = 6.dp
private const val MARKED_COVER_ALPHA = 0.5f
private const val MARKED_TEXT_ALPHA = 0.6f
private const val DISABLED_BAR_ALPHA = 0.45f
private const val UNDO_VISIBLE_MS = 8_000L // плашка «Отменить» после «Убрать отмеченные» — `seconds: 8` на iPhone
private const val HASH_MULTIPLIER = 31

/** Где ищем дубли: свой плейлист или Любимые. */
sealed interface DupesSource {
    data class Playlist(val id: String) : DupesSource
    data object Liked : DupesSource

    /** Любимые идут от новых к старым: «добавлен раньше» — копия ниже в списке. В плейлисте — выше. */
    val newestFirst: Boolean get() = this is Liked

    /** Треки списка; `null` — плейлиста уже нет. Меняется, когда список поменяли (правка, «Отменить», синк) — лист ищет заново. */
    fun tracks(): Flow<List<Track>?> = when (this) {
        is Playlist -> SonarApp.playlists.playlists.map { lists -> lists.firstOrNull { it.id == id }?.tracks }
        Liked -> SonarApp.library.liked
    }

    /** Убрать по местам; возвращает убранное для [restore]. */
    fun remove(spots: List<PlaylistSpot>): List<PlaylistSpot> = when (this) {
        is Playlist -> SonarApp.playlists.removeAt(spots, id)
        // явное массовое действие: защита от массового удаления лайков на 10 минут снимается (до самого удаления), но только
        // если есть что убирать
        Liked -> DupeRemoval.run(
            spots,
            current = SonarApp.library.liked.value,
            allowMassDelete = SonarApp.sync::allowMassDelete,
            remove = SonarApp.library::removeLikedAt,
        )
    }

    /** Вернуть убранное на те же места; сколько вернулось. */
    fun restore(spots: List<PlaylistSpot>): Int = when (this) {
        is Playlist -> SonarApp.playlists.restore(spots, id)
        Liked -> SonarApp.library.restoreLiked(spots)
    }
}

/** Список и ключ сверки: меняется, когда поменялись ref или порядок — только тогда лист ищет заново. */
private data class Scan(val tracks: List<Track>?, val key: Int)

private fun Flow<List<Track>?>.scans(): Flow<Scan> =
    map { tracks -> Scan(tracks, tracks?.fold(1) { hash, track -> hash * HASH_MULTIPLIER + track.ref.hashCode() } ?: 0) }
        .distinctUntilChanged { old, new -> old.key == new.key && (old.tracks == null) == (new.tracks == null) }

/**
 * @param title название списка (для Любимых — уже переведённое).
 * @param onRemoved после «Убрать отмеченные»: плашка «Отменить» для экрана списка; лист при этом закрывается ([onDismiss]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DupesSheet(
    source: DupesSource, title: String, onRemoved: (ListUndo) -> Unit, onDismiss: () -> Unit,
    removeChecked: ((List<PlaylistSpot>) -> List<PlaylistSpot>)? = null,
) {
    val context = LocalContext.current
    val scan by remember(source) { source.tracks().scans() }.collectAsState(initial = null)
    var groups by remember { mutableStateOf<List<DupeSpotGroup>>(emptyList()) }
    var marks by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var loading by remember { mutableStateOf(true) }
    val toRemove = DupePick.spots(groups, marks).size

    // правка списка (в том числе «Отменить» или синк) — сверка заново; тысячи треков считаются заметно — не на главном потоке
    var showEditions by remember(source) { mutableStateOf(false) }
    val owner = remember(source) { SonarApp.account.ownerGeneration.value }
    val current = scan
    LaunchedEffect(current?.key, current?.tracks == null) {
        val tracks = current?.tracks
        if (current == null) return@LaunchedEffect
        val found = if (tracks == null) emptyList() else withContext(Dispatchers.Default) { DupePick.groups(tracks, source.newestFirst) }
        groups = found
        marks = DupePick.initialMarks(found)
        loading = false
    }

    // тосты и «Отменить» переживают закрытие листа — контекст приложения, не листа
    val appContext = context.applicationContext
    fun say(text: String) = Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()

    fun removeMarked() {
        val picked = DupePick.spots(groups, marks)
        val removed = removeChecked?.invoke(picked) ?: source.remove(picked)
        if (removed.isEmpty()) {
            say(t("Нечего убирать — список уже поменялся"))
        } else {
            onRemoved(
                ListUndo(t("Убрано {tracks}", mapOf("tracks" to tracksCount(removed.size))), UNDO_VISIBLE_MS) {
                    val back = source.restore(removed)
                    say(if (back > 0) t("Вернул {tracks}", mapOf("tracks" to tracksCount(back))) else t("Нечего возвращать"))
                },
            )
        }
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background,
    ) {
        Column(Modifier.navigationBarsPadding().fillMaxWidth()) {
            Header(title, groups, Modifier.padding(horizontal = Sp.gutter))
            current?.tracks?.let { rows ->
                if (rows.size > 1) {
                    Box(Modifier.padding(horizontal = Sp.gutter)) {
                        com.folzy.sonar.ui.components.DialogButton(t("Версии песен"), { showEditions = true })
                    }
                    if (showEditions) SongEditions(source, rows, owner) { showEditions = false }
                }
            }
            when {
                loading -> Box(Modifier.fillMaxWidth().padding(top = Sp.s6, bottom = Sp.s6), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Theme.textSecondary, modifier = Modifier.size(SpinnerSide), strokeWidth = Line.strong)
                }
                groups.isEmpty() -> Empty()
                else -> LazyColumn(
                    Modifier.weight(1f, fill = false).padding(top = Sp.s3),
                    verticalArrangement = Arrangement.spacedBy(Sp.s3),
                ) {
                    items(groups, key = { it.id }) { group ->
                        GroupCard(group, marks, onMarks = { marks = it }, modifier = Modifier.padding(horizontal = Sp.gutter))
                    }
                }
            }
            if (!loading && groups.isNotEmpty()) RemoveBar(toRemove, onClick = ::removeMarked)
        }
    }
}

@Composable
private fun Header(title: String, groups: List<DupeSpotGroup>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        Text(t("Дубли"), style = TypeScale.h2.style(), color = Theme.text, maxLines = 1)
        Text(
            text = t("В «{title}»", mapOf("title" to title)) + " · " + t("Без сети, по названию, исполнителю и длительности"),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (groups.isNotEmpty()) {
            Text(
                text = t("Групп: {groups} · лишних: {tracks}", mapOf("groups" to groups.size.toString(), "tracks" to tracksCount(DupePick.extraCount(groups)))),
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun Empty() {
    Column(Modifier.fillMaxWidth().padding(vertical = Sp.s7), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(EmptyGap)) {
        Text(t("Дублей нет"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
        Text(t("Каждый трек здесь — один раз."), style = TypeScale.small.style(), color = Theme.textSecondary)
    }
}

@Composable
private fun GroupCard(group: DupeSpotGroup, marks: Set<Int>, onMarks: (Set<Int>) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().background(Theme.raised, RoundedCornerShape(GroupRadius)).padding(GroupPadding)) {
        for (item in group.items) {
            DupeRow(item, group, marks, onMarks)
        }
    }
}

@Composable
private fun DupeRow(item: DupeItem, group: DupeSpotGroup, marks: Set<Int>, onMarks: (Set<Int>) -> Unit) {
    val marked = item.index in marks
    val last = !marked && DupePick.kept(group, marks) <= 1
    val state = if (marked) t("Уберётся") else t("Остаётся")
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.s1, vertical = RowPaddingVertical),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .semantics { contentDescription = item.track.title + ", " + state }
                .pressable(scale = 0.99f, enabled = !last) { onMarks(DupePick.toggled(marks, group, item.index)) },
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(on = !marked)
            CoverImage(item.track.coverUrl, CoverSide, CoverRadius, Modifier.alpha(if (marked) MARKED_COVER_ALPHA else 1f))
            Column(Modifier.weight(1f).alpha(if (marked) MARKED_TEXT_ALPHA else 1f), verticalArrangement = Arrangement.spacedBy(TextGap)) {
                Text(
                    text = item.track.title,
                    style = TypeScale.body.style(FontWeight.Medium),
                    color = Theme.text,
                    textDecoration = if (marked) TextDecoration.LineThrough else null,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(item.track.artist, style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = caption(item, group, marked),
                    style = TypeScale.small.style(),
                    color = if (marked) Theme.danger else Theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (group.items.size > 2 || marked) {
            Text(
                text = t("Только этот"),
                style = TypeScale.small.style(FontWeight.SemiBold),
                color = Theme.textSecondary,
                maxLines = 1,
                modifier = Modifier.pressable(scale = 0.96f) { onMarks(DupePick.keepingOnly(marks, group, item.index)) }.padding(Sp.s2),
            )
        }
    }
}

@Composable
private fun Checkbox(on: Boolean) {
    val shape = RoundedCornerShape(CheckboxRadius)
    Box(
        Modifier
            .size(CheckboxSide)
            .background(if (on) Theme.text else Color.Transparent, shape)
            .border(BorderStroke(CheckboxBorder, if (on) Theme.text else Theme.textSecondary), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = Theme.background, modifier = Modifier.size(CheckSide))
    }
}

/** «Остаётся · Лучший звук · 3:21» / «Уберётся · Тот же трек ещё раз · 3:21». */
private fun caption(item: DupeItem, group: DupeSpotGroup, marked: Boolean): String {
    val parts = mutableListOf(if (marked) t("Уберётся") else t("Остаётся"))
    group.keeper?.let { keeper ->
        parts += if (item.index == keeper.index) keeperText(group) else reasonText(item.track, keeper.track)
    }
    if (!item.track.available) parts += t("недоступен")
    if (item.track.durationMs > 0) parts += formatDuration(item.track.durationMs)
    return parts.joinToString(" · ")
}

private fun reasonText(item: Track, keeper: Track): String = when (DupePick.reason(item, keeper)) {
    DupeReason.Same -> t("Тот же трек ещё раз")
    DupeReason.Similar -> t("Почти то же название")
    DupeReason.Service -> {
        val name = ServiceRegistry.serviceOf(item.ref)?.let { t(ServiceRegistry.info(it).name) }.orEmpty()
        t("Из сервиса «{service}»", mapOf("service" to name))
    }
}

private fun keeperText(group: DupeSpotGroup): String = when (DupePick.keeperReason(group)) {
    DupeKeepReason.Available -> t("Доступен, остальные — нет")
    DupeKeepReason.Quality -> t("Лучший звук")
    DupeKeepReason.Earlier -> t("Добавлен раньше")
}

@Composable
private fun RemoveBar(count: Int, onClick: () -> Unit) {
    val enabled = count > 0
    Row(
        Modifier
            .padding(horizontal = Sp.gutter)
            .padding(top = Sp.s2, bottom = Sp.s4)
            .fillMaxWidth()
            .height(BarHeight)
            .alpha(if (enabled) 1f else DISABLED_BAR_ALPHA)
            .pressable(scale = 0.98f, enabled = enabled, onClick = onClick)
            .background(Theme.text, CircleShape),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_trash), contentDescription = null, tint = Theme.background, modifier = Modifier.size(TrashSide))
        Text(
            text = t("Убрать отмеченные ({count})", mapOf("count" to count.toString())),
            style = TypeScale.body.style(FontWeight.Bold),
            color = Theme.background,
            maxLines = 1,
            modifier = Modifier.padding(start = Sp.s2),
        )
    }
}
