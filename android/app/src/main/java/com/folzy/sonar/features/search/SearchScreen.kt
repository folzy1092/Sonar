package com.folzy.sonar.features.search

import androidx.annotation.DrawableRes
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import android.view.KeyEvent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.selected
import com.folzy.sonar.ui.components.LocalTrackMenu
import com.folzy.sonar.ui.components.TrackMenuOpener
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.net.OfflineFlag
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.core.providers.CatalogLink
import com.folzy.sonar.core.importer.CATALOG_EXTERNAL
import com.folzy.sonar.features.account.openExternal
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.R
import com.folzy.sonar.features.settings.LibrarySwipeRow
import com.folzy.sonar.features.settings.ListContext
import com.folzy.sonar.features.settings.ListSwipes
import com.folzy.sonar.features.settings.listSwipes
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.search.Autocomplete
import com.folzy.sonar.ui.components.ChipPill
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.GridTile
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.ReleaseCard
import com.folzy.sonar.ui.components.RoundArtistCard
import com.folzy.sonar.ui.components.SectionTitle
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Поиск — порт `SearchView` iPhone (`ios/Sonar/Features/Search/SearchView.swift`): поле-капсула, справа круг сервиса,
// подсказка-дописывание, чипы Всё · Треки · Альбомы · Артисты, «Недавнее» при пустом запросе, выдача. Ссылки из буфера и
// плейлисты в этом шаге не портированы. Логика — `SearchController`, здесь только вид.

private const val FIELD_ALPHA = 0.92f
private const val SUGGESTION_ALPHA = 0.7f
private const val TOP_TRACKS = 5
private const val SHELF_GAP = 16
private const val GRID_GAP = 14
private val FieldHeight = 52.dp
private val HistoryRowHeight = 52.dp

@Composable
fun SearchScreen(
    controller: SearchController,
    env: PageEnv,
    onOpenArtist: (Artist) -> Unit,
    onOpenAlbum: (Album) -> Unit,
    onOpenServices: () -> Unit,
    onImportCatalog: (String) -> Unit,
    onPlay: (tracks: List<Track>, index: Int) -> Unit,
    onNext: (Track) -> Unit,
) {
    val state = controller.state.collectAsState().value
    val context = LocalContext.current
    val isCatalog = remember(state.query, state.versionLookup) { !state.versionLookup && CatalogLink.onCatalogHost(state.query) }
    val catalog = remember(state.query, isCatalog) { if (isCatalog) CatalogLink.parse(state.query.trim()) else null }
    val catalogAvailability = rememberCatalogAccess()
    val access = catalogAvailability.access
    val catalogSource = state.catalog?.takeUnless { state.offline || state.versionLookup }
    val key = listOf(state.viewKey(), state.versionLookup, catalogSource, state.catalogKind)
    val listState = remember(controller, key) { LazyListState(controller.position.index, controller.position.offset) }
    val selected = remember(controller, key) { mutableStateOf(controller.position.selected) }
    val shown = rememberSearchMatching(state)
    // Каркас на время чтения анализа не должен обрезать позицию выдачи до первой строки.
    val placeholder = remember { LazyListState() }
    val visibleState = if (shown.displayed.loading) placeholder else listState
    DisposableEffect(controller, key) {
        onDispose {
            controller.savePosition(state, SearchPosition(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, selected.value))
        }
    }
    var options by remember { mutableStateOf(false) }
    var sourceMenu by remember { mutableStateOf(false) }
    if (options && catalogSource == null) SearchFilterSheet(controller, state) { options = false }
    PageScrollEffects(visibleState, env)
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current

    Column(Modifier.fillMaxSize().imePadding().padding(top = env.padding.calculateTopPadding())) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Sp.gutter).padding(top = Sp.s2),
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchField(
                query = state.query,
                currentQuery = { controller.state.value.query },
                onQuery = { controller.setQuery(it) },
                onSubmit = {
                    controller.submit()
                    focus.clearFocus()
                },
                onFocus = { focused = it },
                modifier = Modifier.weight(1f),
            )
            if (!isCatalog && catalogSource == null) CircleButton(if (state.filters.active) R.drawable.ic_filter_fill else R.drawable.ic_filter,
                t("Фильтры поиска"), onClick = { focus.clearFocus(); options = true })
            if (!state.offline && !isCatalog) Box {
                CircleButton(
                    icon = catalogSource?.let(::catalogIcon) ?: serviceIcon(state.service),
                    contentDescription = t("Искать в: {service}", mapOf("service" to (catalogSource?.label ?: t(state.service.info.name)))),
                    onClick = { focus.clearFocus(); sourceMenu = true },
                )
                DropdownMenu(expanded = sourceMenu, onDismissRequest = { sourceMenu = false },
                    containerColor = Theme.raised) {
                    for (service in (state.available + state.service).distinct()) {
                        DropdownMenuItem(
                            text = { Text(t(service.info.name), color = Theme.text, fontWeight = if (catalogSource == null && state.service == service) FontWeight.SemiBold else FontWeight.Normal) },
                            leadingIcon = { Icon(painterResource(serviceIcon(service)), null, tint = Theme.text, modifier = Modifier.size(22.dp)) },
                            modifier = Modifier.semantics { this.selected = catalogSource == null && state.service == service },
                            onClick = { sourceMenu = false; controller.selectService(service) },
                        )
                    }
                    if (!state.versionLookup) for (brand in listOf(CatalogBrand.Apple, CatalogBrand.Deezer)) {
                        val enabled = access?.canSearch(brand) == true
                        DropdownMenuItem(
                            text = { Text(brand.label + " · " + t(when {
                                enabled -> "Каталог"
                                catalogAvailability.checking -> "Загрузка…"
                                !catalogAvailability.signedIn -> "Для импорта войди в аккаунт Sonar."
                                access == null -> "Не удалось проверить каталог"
                                else -> "Недоступно"
                            }),
                                color = if (enabled) Theme.text else Theme.textSecondary, fontWeight = if (catalogSource == brand) FontWeight.SemiBold else FontWeight.Normal) },
                            leadingIcon = { Icon(painterResource(catalogIcon(brand)), null, tint = Theme.textSecondary, modifier = Modifier.size(22.dp)) },
                            enabled = enabled,
                            modifier = Modifier.semantics { this.selected = catalogSource == brand },
                            onClick = { sourceMenu = false; controller.selectCatalog(brand) },
                        )
                    }
                }
            }
        }
        if (isCatalog) {
            Column(SideGutter.padding(top = Sp.s4).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                if (catalog == null) {
                    HintCard(R.drawable.ic_link, t("Это не ссылка на плейлист или альбом"))
                } else {
                    val importUrl = catalog.importSourceUrl
                    if (!state.offline && catalog.brand != CatalogBrand.VK && catalog.kind == "artist") {
                        val parts = java.net.URI(catalog.url).path.split('/')
                        key(catalog.url) { AppleCatalogSearch(provider = catalog.brand, artistId = parts.last(), storefront = if (catalog.brand == CatalogBrand.Apple) parts[1] else "us", availability = catalogAvailability, isCurrent = { controller.currentCatalog(state) }, onImport = onImportCatalog) }
                    }
                    Text(t(catalog.brand.label), style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text)
                    if (catalog.brand == CatalogBrand.Apple && importUrl != null) {
                        HintCard(R.drawable.ic_link, t("Для импорта ссылки нужен вход в Sonar и доступ сервера к каталогу Apple Music. Без него выбери XML или открой ссылку в Apple Music."))
                    } else if (importUrl == null && catalog.brand != CatalogBrand.Deezer) {
                        HintCard(R.drawable.ic_link, t(CATALOG_EXTERNAL))
                    }
                    if (state.offline) Text(t("Выйди из офлайна, чтобы продолжить поиск."), style = TypeScale.small.style(), color = Theme.textSecondary)
                    ListenCapsule(if (importUrl != null) t("Проверить и перенести") else t("Открыть в {service}", mapOf("service" to t(catalog.brand.label))),
                        if (importUrl != null) R.drawable.ic_transfer else R.drawable.ic_external_link,
                        onClick = {
                            if (controller.current(state) && !OfflineFlag.isOn && !state.offline) {
                                focus.clearFocus()
                                if (importUrl != null) onImportCatalog(importUrl) else openExternal(context, catalog.url)
                            }
                        }, modifier = Modifier.fillMaxWidth(), enabled = !state.offline)
                    if (importUrl != null) Text(t("Открыть в {service}", mapOf("service" to catalog.brand.label)), color = Theme.accent,
                        modifier = Modifier.pressable(role = androidx.compose.ui.semantics.Role.Button, enabled = !state.offline,
                            onClick = { if (controller.current(state) && !OfflineFlag.isOn) openExternal(context, catalog.url) }).padding(vertical = Sp.s2))
                }
            }
            return@Column
        }
        val suggestion = if (focused && catalogSource == null) controller.suggestion(state.query) else null
        if (suggestion != null) {
            SuggestionChip(state.query, suggestion, onAccept = {
                controller.accept(suggestion)
                focus.clearFocus()
            })
        }
        if (catalogSource != null) {
            CatalogKindChips(catalogSource, state.catalogKind, controller::setCatalogKind, Modifier.padding(top = 14.dp))
        } else if (!state.offline) KindChips(state.kind, controller::setKind, Modifier.padding(top = 14.dp))
        val following = com.folzy.sonar.features.settings.mobileFlag(com.folzy.sonar.features.settings.MobileOption.FOLLOW, true)
        val swipes = listSwipes(ListContext.Library)
        LazyColumn(
            state = visibleState,
            modifier = env.modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 10.dp, bottom = env.padding.calculateBottomPadding()),
        ) {
            if (catalogSource != null) {
                item(key = "catalog:" + catalogSource.name) {
                    Column(SideGutter.padding(bottom = Sp.s3)) {
                        AppleCatalogSearch(provider = catalogSource, query = state.query.trim(),
                            selectedKind = state.catalogKind, availability = catalogAvailability,
                            isCurrent = { controller.currentCatalog(state) }, onImport = onImportCatalog)
                    }
                }
            } else {
                if (state.versionLookup) item(key = "versions-note") {
                HintCard(R.drawable.ic_info, t("E — метка сервиса о нецензурной лексике. Без неё версия может быть как оригинальной, так и отредактированной."),
                    SideGutter.padding(bottom = Sp.s2))
                Text(t("При прослушивании действуют обычные настройки источника и резерва."),
                    style = TypeScale.small.style(), color = Theme.textSecondary, modifier = SideGutter.padding(bottom = Sp.s2))
            }
            body(state, shown, selected, swipes, controller, onOpenArtist, onOpenAlbum, onOpenServices,
                { tracks, index -> com.folzy.sonar.features.settings.MobilePlaybackRules.row(tracks, index, following && !state.versionLookup, onPlay) }, onNext, { focus.clearFocus() })
            }
        }
    }
}

@DrawableRes
private fun serviceIcon(service: Service): Int = when (service) {
    Service.Soundcloud -> R.drawable.ic_soundcloud
    Service.Yandex -> R.drawable.ic_yandex_music
    Service.Youtube -> R.drawable.ic_youtube_music
}

// region Поле и чипы

@Composable
private fun SearchField(
    query: String,
    currentQuery: () -> String,
    onQuery: (String) -> Unit,
    onSubmit: () -> Unit,
    onFocus: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var value by remember { mutableStateOf(TextFieldValue(query)) }
    val requester = remember { FocusRequester() }
    // текст изменился снаружи (подсказка, «Недавнее»): поле берёт его и ставит курсор в конец
    LaunchedEffect(query) {
        if (applySearchQuery(value.text, query, currentQuery())) {
            value = TextFieldValue(query, TextRange(query.length))
        }
    }
    Row(
        modifier
            .height(FieldHeight)
            .background(Theme.raised.copy(alpha = FIELD_ALPHA), CircleShape)
            .padding(horizontal = Sp.s5 - 4.dp),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_search), contentDescription = null, tint = Theme.text, modifier = Modifier.size(22.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.text.isEmpty()) {
                Text(t("Поиск"), Modifier.clearAndSetSemantics { }, style = TypeScale.body.style(), color = Theme.textTertiary, maxLines = 1)
            }
            BasicTextField(
                value = value,
                onValueChange = {
                    value = it
                    onQuery(it.text)
                },
                singleLine = true,
                textStyle = TypeScale.body.style().copy(color = Theme.text),
                cursorBrush = SolidColor(Theme.text),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(requester).onFocusChanged { onFocus(it.isFocused) }
                    .semantics { contentDescription = t("Поиск") },
            )
        }
        if (value.text.isNotEmpty()) {
            Box(
                Modifier
                    .size(28.dp)
                    .pressable(scale = 0.85f) {
                        value = TextFieldValue("")
                        onQuery("")
                        requester.requestFocus()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = t("Очистить"), tint = Theme.textSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** Чип «Onda Andar ↗»: набранное обычным, дописываемое бледным; тап — принять и искать. */
@Composable
private fun SuggestionChip(query: String, suggestion: Autocomplete.Suggestion, onAccept: () -> Unit) {
    val text: AnnotatedString = buildAnnotatedString {
        if (suggestion.relayout) {
            withStyle(SpanStyle(color = Theme.text)) { append(suggestion.full) }
        } else {
            withStyle(SpanStyle(color = Theme.text)) { append(query) }
            withStyle(SpanStyle(color = Theme.textSecondary)) { append(suggestion.tail) }
        }
    }
    Row(
        Modifier
            .padding(horizontal = Sp.gutter)
            .padding(top = 10.dp)
            .height(36.dp)
            .pressable(scale = 0.95f, onClick = onAccept)
            .semantics { contentDescription = t("Дописать: {text}", mapOf("text" to suggestion.full)) }
            .background(Theme.raised.copy(alpha = SUGGESTION_ALPHA), CircleShape)
            .padding(horizontal = Sp.s4),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = TypeScale.body.style(FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Icon(painterResource(R.drawable.ic_arrow_right), contentDescription = null,
            tint = Theme.textSecondary, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun KindChips(kind: SearchKind, onKind: (SearchKind) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup().padding(horizontal = Sp.gutter),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (item in SearchKind.entries) {
            ChipPill(kindTitle(item), selected = kind == item, onClick = { onKind(item) })
        }
    }
}

/** Названия чипов — литералами, чтобы их видел сборщик словарей. */
internal fun kindTitle(kind: SearchKind): String = when (kind) {
    SearchKind.All -> t("Всё")
    SearchKind.Tracks -> t("Треки")
    SearchKind.Albums -> t("Альбомы")
    SearchKind.Artists -> t("Артисты")
}

@Composable
private fun CatalogKindChips(brand: CatalogBrand, kind: CatalogKind, onKind: (CatalogKind) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup().padding(horizontal = Sp.gutter),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        for (item in catalogKinds(brand)) {
            val label = when (item) {
                CatalogKind.Track -> t("Треки")
                CatalogKind.Album -> t("Альбомы")
                CatalogKind.Artist -> t("Артисты")
                CatalogKind.Playlist -> t("Плейлисты")
            }
            ChipPill(label, selected = kind == item, onClick = { onKind(item) })
        }
    }
}

// endregion

// region Тело

private val SideGutter = Modifier.padding(horizontal = Sp.gutter)

private fun LazyListScope.body(
    state: SearchState,
    shown: SearchMatching,
    selectedRow: MutableState<Int?>,
    swipes: ListSwipes,
    controller: SearchController,
    onOpenArtist: (Artist) -> Unit,
    onOpenAlbum: (Album) -> Unit,
    onOpenServices: () -> Unit,
    onPlay: (List<Track>, Int) -> Unit,
    onNext: (Track) -> Unit,
    dismissKeyboard: () -> Unit,
) {
    when (val body = shown.displayed.body) {
        SearchBody.Idle -> idle(state, controller, onOpenServices, dismissKeyboard)
        SearchBody.Loading -> item(key = "loading") { TrackRowsSkeleton(SideGutter) }
        is SearchBody.Failed -> item(key = "failed") {
            val connect = state.versionLookup && state.service !in state.available
            HintCard(R.drawable.ic_info, body.message, SideGutter.padding(top = Sp.s2),
                actionLabel = if (connect) t("Подключить") else null, onAction = if (connect) onOpenServices else null)
        }
        SearchBody.Empty -> item(key = "empty") {
            if (state.filters.active && state.tracks.isNotEmpty()) {
                HintCard(R.drawable.ic_filter, t("Нет совпадений с фильтрами"), SideGutter.padding(top = Sp.s2))
            } else if (state.offline) OfflineHint() else NothingFound()
        }
        SearchBody.Results -> results(
            shown.displayed, SearchActions(shown.original, selectedRow, swipes, onNext) { controller.current(state) },
            onPlay = { list, index ->
                controller.openTrackResult(state, list, index, { SonarApp.removedTracks.isMarked(it) }) {
                    dismissKeyboard()
                    onPlay(list, index)
                }
            },
            onOpenArtist = { artist -> controller.openResult(state) { onOpenArtist(artist) } },
            onOpenAlbum = { album -> controller.openResult(state) { onOpenAlbum(album) } },
        )
    }
}

@Composable
private fun OfflineHint() {
    HintCard(R.drawable.ic_search, t("В офлайне ищем только среди скачанного и локального."), SideGutter.padding(top = 6.dp))
}

@Composable
private fun NothingFound() {
    Text(
        text = t("Ничего не нашлось"),
        style = TypeScale.small.style(),
        color = Theme.textSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(top = 30.dp),
    )
}

// endregion

// region Недавнее

private fun LazyListScope.idle(state: SearchState, controller: SearchController, onOpenServices: () -> Unit, dismissKeyboard: () -> Unit) {
    val needsConnect = !state.offline && state.available.isEmpty()
    if (needsConnect) {
        item(key = "connect") {
            HintCard(
                icon = R.drawable.ic_link,
                text = t("Без входа ищу только в SoundCloud. Подключи сервис, чтобы искать со своим аккаунтом."),
                modifier = SideGutter.padding(bottom = Sp.s3),
                actionLabel = t("Подключить"),
                onAction = onOpenServices,
            )
        }
    }
    if (state.history.isEmpty()) {
        if (!needsConnect) {
            item(key = "hint") {
                if (state.offline) OfflineHint()
                else HintCard(R.drawable.ic_search, t("Ищи треки, альбомы и артистов SoundCloud и Яндекс Музыки"), SideGutter.padding(top = 6.dp))
            }
        }
        return
    }
    item(key = "history-title") {
        Row(SideGutter.fillMaxWidth().padding(bottom = Sp.s1), verticalAlignment = Alignment.CenterVertically) {
            Text(t("Недавнее"), style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.weight(1f))
            Text(
                t("Очистить"), style = TypeScale.small.style(), color = Theme.textSecondary,
                modifier = Modifier.pressable(scale = 0.95f, onClick = controller::clearHistory).padding(vertical = Sp.s2),
            )
        }
    }
    items(state.history, key = { "history-$it" }) { item ->
        HistoryRow(item, onPick = {
            dismissKeyboard()
            controller.setQuery(item, immediately = true)
            controller.remember(item)
        }, onForget = { controller.forget(item) })
    }
}

@Composable
private fun HistoryRow(text: String, onPick: () -> Unit, onForget: () -> Unit) {
    Row(
        SideGutter.fillMaxWidth().height(HistoryRowHeight).pressable(scale = 0.98f, role = null, onClick = onPick),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_history), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(24.dp))
        Text(text, style = TypeScale.body.style(), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Box(
            Modifier.width(36.dp).height(44.dp).pressable(scale = 0.85f, onClick = onForget),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = t("Убрать из истории"), tint = Theme.textSecondary, modifier = Modifier.size(22.dp))
        }
    }
}

// endregion

// region Выдача

private fun LazyListScope.results(
    state: SearchState,
    actions: SearchActions,
    onPlay: (List<Track>, Int) -> Unit,
    onOpenArtist: (Artist) -> Unit,
    onOpenAlbum: (Album) -> Unit,
) {
    when (state.kind) {
        SearchKind.All -> {
            trackRows(state.tracks.take(TOP_TRACKS), 0, state.tracks, actions, onPlay)
            if (state.more.artists.isNotEmpty()) artistsShelf(state.more.artists, onOpenArtist)
            if (state.more.albums.isNotEmpty()) albumsShelf(state.more.albums, onOpenAlbum)
            if (state.tracks.size > TOP_TRACKS) {
                item(key = "more-title") { SectionTitle(t("Ещё треки"), SideGutter) }
                trackRows(state.tracks.drop(TOP_TRACKS), TOP_TRACKS, state.tracks, actions, onPlay)
            }
        }
        SearchKind.Tracks -> trackRows(state.tracks, 0, state.tracks, actions, onPlay)
        SearchKind.Albums -> grid(state.more.albums, key = { it.ref }) { album, side ->
            GridTile(album.title, album.artist, album.coverUrl, side, round = false, onClick = { onOpenAlbum(album) })
        }
        SearchKind.Artists -> grid(state.more.artists, key = { it.ref }) { artist, side ->
            GridTile(artist.name, t("Исполнитель"), artist.avatarUrl, side, round = true, onClick = { onOpenArtist(artist) })
        }
    }
}

private class SearchActions(
    val original: List<Int>, val selectedRow: MutableState<Int?>,
    val swipes: ListSwipes, val onNext: (Track) -> Unit, val current: () -> Boolean,
)

private fun LazyListScope.trackRows(
    list: List<Track>, offset: Int, all: List<Track>, actions: SearchActions, onPlay: (List<Track>, Int) -> Unit,
) {
    items(list.size, key = { "track-${list[it].ref}-${actions.original[it + offset]}" }) { index ->
        val track = list[index]
        val row = actions.original[index + offset]
        val chosen = row == actions.selectedRow.value
        val menu = LocalTrackMenu.current
        fun select() { if (actions.current()) actions.selectedRow.value = row }
        fun open() {
            if (!actions.current()) return
            select()
            menu?.openChecked(track, null, actions.current, null)
        }
        val opener = menu?.let { TrackMenuOpener { _, _ -> open() } }
        CompositionLocalProvider(LocalTrackMenu provides opener) {
            LibrarySwipeRow(actions.swipes, track, row, valid = actions.current) {
                TrackRow(track, onClick = { select(); onPlay(all, index + offset) },
                    actionSemantics = Modifier.semantics { selected = chosen },
                    modifier = SideGutter
                        .background(if (chosen) Theme.raised else androidx.compose.ui.graphics.Color.Transparent,
                            androidx.compose.foundation.shape.RoundedCornerShape(Sp.s3))
                        .onFocusChanged { if (it.hasFocus) select() }
                        .onPreviewKeyEvent { event ->
                            val key = event.nativeKeyEvent
                            val action = searchShortcut(key.keyCode, key.isShiftPressed, key.isCtrlPressed)
                                ?: return@onPreviewKeyEvent false
                            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0 && actions.current()) {
                                select()
                                when (action) {
                                    SearchShortcut.Menu -> open()
                                    SearchShortcut.Next -> if (track.available &&
                                        !SonarApp.removedTracks.isMarked(track.ref) &&
                                        (!OfflineFlag.isOn || SonarApp.offline.isAvailable(track.ref))
                                    ) actions.onNext(track)
                                }
                            }
                            true
                        },
                )
            }
        }
    }
}

private fun LazyListScope.artistsShelf(artists: List<Artist>, onOpen: (Artist) -> Unit) {
    item(key = "artists-title") { SectionTitle(t("Артисты"), SideGutter) }
    item(key = "artists") {
        LazyRow(contentPadding = PaddingValues(horizontal = Sp.gutter), horizontalArrangement = Arrangement.spacedBy(SHELF_GAP.dp)) {
            itemsIndexed(artists, key = { index, it -> "${it.ref}-$index" }) { _, artist -> RoundArtistCard(artist.name, artist.avatarUrl, onClick = { onOpen(artist) }) }
        }
    }
}

private fun LazyListScope.albumsShelf(albums: List<Album>, onOpen: (Album) -> Unit) {
    item(key = "albums-title") { SectionTitle(t("Альбомы"), SideGutter) }
    item(key = "albums") {
        LazyRow(contentPadding = PaddingValues(horizontal = Sp.gutter), horizontalArrangement = Arrangement.spacedBy(SHELF_GAP.dp)) {
            itemsIndexed(albums, key = { index, it -> "${it.ref}-$index" }) { _, album -> ReleaseCard(album, onClick = { onOpen(album) }) }
        }
    }
}

/** Сетка в две колонки: сторона плитки — половина ширины без полей и просвета. */
private fun <T> LazyListScope.grid(
    list: List<T>,
    key: (T) -> String,
    tile: @Composable (T, Dp) -> Unit,
) {
    if (list.isEmpty()) {
        item(key = "grid-empty") { NothingFound() }
        return
    }
    val rows = list.chunked(2)
    items(rows.size, key = { "grid-${key(rows[it].first())}-$it" }) { index ->
        val side = ((LocalConfiguration.current.screenWidthDp.dp - Sp.gutter * 2 - GRID_GAP.dp) / 2)
        Row(SideGutter.fillMaxWidth().padding(top = if (index == 0) 6.dp else 22.dp), horizontalArrangement = Arrangement.spacedBy(GRID_GAP.dp)) {
            for (item in rows[index]) tile(item, side)
        }
    }
}

// endregion
