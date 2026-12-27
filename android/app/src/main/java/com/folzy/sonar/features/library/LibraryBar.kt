package com.folzy.sonar.features.library

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Верх вкладки «Медиатека» — порт `topBar`, `searchField` и `tabs` из `LibraryView` iPhone: капсула «фильтр · сортировка»,
// поиск и «+», затем крупные вкладки Все / Плейлисты / Альбомы / Исполнители.

private val BarButton = 52.dp
private val FieldHeight = 48.dp
private const val SURFACE_ALPHA = 0.92f
private const val DIM_TAB_ALPHA = 0.55f

@Composable
fun LibraryTopBar(
    filter: LibraryFilter,
    searching: Boolean,
    onSort: (LibrarySort) -> Unit,
    onSource: (SourceFilter) -> Unit,
    onToggleSearch: () -> Unit,
    onCreate: () -> Unit,
    onCreateSmart: () -> Unit,
    modifier: Modifier = Modifier,
    /** Пункты переноса в меню «+»: `null` — пункта нет (в офлайне оба `null`). */
    onImportFromServices: (() -> Unit)? = null,
    onImportByLink: (() -> Unit)? = null,
    onFolders: (() -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.background(Theme.raised.copy(alpha = SURFACE_ALPHA), CircleShape)) {
            SourceMenu(filter.source, onSource)
            SortMenu(filter.sort, onSort)
        }
        Box(Modifier.weight(1f))
        CircleButton(
            icon = if (searching) R.drawable.ic_close else R.drawable.ic_search,
            contentDescription = if (searching) t("Закрыть") else t("Поиск"),
            onClick = onToggleSearch,
            size = BarButton,
        )
        PlusMenu(onCreate, onCreateSmart, onImportFromServices, onImportByLink, onFolders, Modifier.padding(start = Sp.s3))
    }
}

/** «+»: меню «Новый плейлист / Умный плейлист — по правилам / Импорт из сервисов / Перенести по ссылке» (последние два — не в офлайне). */
@Composable
private fun PlusMenu(
    onCreate: () -> Unit,
    onCreateSmart: () -> Unit,
    onImportFromServices: (() -> Unit)?,
    onImportByLink: (() -> Unit)?,
    onFolders: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val items = buildList {
        add(MenuItem(t("Новый плейлист"), onCreate))
        onFolders?.let { add(MenuItem(t("Папки"), it)) }
        add(MenuItem(t("Умный плейлист — по правилам"), onCreateSmart))
        onImportFromServices?.let { add(MenuItem(t("Импорт из сервисов"), it)) }
        onImportByLink?.let { add(MenuItem(t("Перенести по ссылке"), it)) }
    }
    Box(modifier) {
        CircleButton(
            icon = R.drawable.ic_plus,
            contentDescription = t("Новый плейлист"),
            onClick = { open = true },
            size = BarButton,
        )
        PopupMenu(expanded = open, onDismiss = { open = false }, items = items)
    }
}

@Composable
private fun SourceMenu(source: SourceFilter, onSource: (SourceFilter) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        BarIcon(R.drawable.ic_sort_lines, t("Фильтр по сервису"), tint = if (source == SourceFilter.All) Theme.text else Theme.accent) { open = true }
        PopupMenu(
            expanded = open,
            onDismiss = { open = false },
            items = SourceFilter.entries.map { MenuItem(sourceTitle(it), onClick = { onSource(it) }, selected = it == source) },
        )
    }
}

@Composable
private fun SortMenu(sort: LibrarySort, onSort: (LibrarySort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        BarIcon(R.drawable.ic_sort_arrows, t("Сортировка"), tint = Theme.text) { open = true }
        PopupMenu(
            expanded = open,
            onDismiss = { open = false },
            items = LibrarySort.entries.map { MenuItem(sortTitle(it), onClick = { onSort(it) }, selected = it == sort) },
        )
    }
}

@Composable
private fun BarIcon(icon: Int, description: String, tint: Color, onClick: () -> Unit) {
    Box(
        Modifier
            .size(BarButton)
            .pressable(scale = 0.9f, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
    }
}

@Composable
internal fun sourceTitle(source: SourceFilter): String = when (source) {
    SourceFilter.All -> t("Все сервисы")
    else -> source.service?.let { ServiceRegistry.info(it).name }.orEmpty()
}

@Composable
private fun sortTitle(sort: LibrarySort): String = when (sort) {
    LibrarySort.Added -> t("По добавлению")
    LibrarySort.Title -> t("По названию")
}

/** Поле поиска по медиатеке: фильтрует плитки на ходу, фокус — с первого кадра. */
@Composable
fun LibrarySearchField(query: String, onQuery: (String) -> Unit, modifier: Modifier = Modifier, hint: String = t("Найти в медиатеке"), autoFocus: Boolean = true) {
    val requester = remember { FocusRequester() }
    LaunchedEffect(autoFocus) { if (autoFocus) requester.requestFocus() }
    Row(
        modifier
            .fillMaxWidth()
            .height(FieldHeight)
            .background(Theme.raised.copy(alpha = SURFACE_ALPHA), CircleShape)
            .padding(horizontal = Sp.s4),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_search), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(20.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    hint, style = TypeScale.body.style(), color = Theme.textTertiary, maxLines = 1,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = TypeScale.body.style().copy(color = Theme.text),
                cursorBrush = SolidColor(Theme.text),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(),
                modifier = Modifier.fillMaxWidth().focusRequester(requester).semantics { contentDescription = hint },
            )
        }
    }
}

/** Крупные вкладки: выбранная ярче, остальные приглушены. */
@Composable
fun ShelfTabs(shelves: List<Shelf>, selected: Shelf, onSelect: (Shelf) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Sp.gutter),
        horizontalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        for (shelf in shelves) {
            Text(
                text = shelfTitle(shelf),
                style = TypeScale.display.style(FontWeight.SemiBold),
                color = if (shelf == selected) Theme.text else Theme.textTertiary.copy(alpha = DIM_TAB_ALPHA),
                maxLines = 1,
                modifier = Modifier.pressable(scale = 0.97f, role = Role.Tab) { onSelect(shelf) },
            )
        }
    }
}

@Composable
private fun shelfTitle(shelf: Shelf): String = when (shelf) {
    Shelf.All -> t("Все")
    Shelf.Playlists -> t("Плейлисты")
    Shelf.Albums -> t("Альбомы")
    Shelf.Artists -> t("Исполнители")
}
