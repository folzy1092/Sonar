package com.folzy.sonar.features.library

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.Covers
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.smart.SmartPlaylistDef
import com.folzy.sonar.core.smart.SmartPlaylistStore
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistMath
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.NameDialog
import com.folzy.sonar.ui.components.PlaylistCollage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Вкладка «Медиатека» — порт `LibraryView` iPhone (`ios/Sonar/Features/Library/LibraryView.swift`): сетка обложек —
// Любимые, «Скачанное», свои плейлисты, умные плейлисты, сохранённые альбомы и исполнители. Что в сетке — `LibraryLogic`.
// Плейлисты сервисов и перенос — слот [servicePlaylists].

/** На широком экране добавляем колонки, на узкой створке не сжимаем обложки до значков. */
internal fun libraryColumns(availableDp: Float): Int =
    if (availableDp < 260f) 1 else ((availableDp + GRID_GAP) / 180f).toInt().coerceIn(2, 6)

private const val GRID_GAP = 14
private const val ROW_GAP = 22
private const val TILE_RADIUS = 20
private const val ART_ALPHA = 0.75f
private val HeartIcon = 30.dp
private val HeartInset = 18.dp
private val TopBarTop = Sp.s2
private val TabsTop = Sp.s4
private val GridTop = 14.dp

/**
 * @param servicePlaylists слот плейлистов сервисов (на «Все» и «Плейлисты», не в офлайне): получает вкладку и поиск Медиатеки;
 * @param importSheet лист «Импорт из сервисов» из меню «+»; @param onImportByLink — экран «Перенести по ссылке».
 */
@Composable
fun LibraryScreen(
    library: LibraryStore,
    playlists: PlaylistStore,
    env: PageEnv,
    onOpenLiked: () -> Unit,
    onOpenDownloaded: () -> Unit,
    onOpenPlaylist: (id: String, name: String) -> Unit,
    onOpenSmart: (id: String) -> Unit,
    onOpenAlbum: (LibraryAlbum) -> Unit,
    onOpenArtist: (LibraryArtist) -> Unit,
    smartStore: SmartPlaylistStore = SonarApp.smart,
    servicePlaylists: (@Composable (Shelf, String) -> Unit)? = null,
    importSheet: (@Composable (onDismiss: () -> Unit) -> Unit)? = null,
    onImportByLink: (() -> Unit)? = null,
) {
    val liked by library.liked.collectAsState()
    val own by playlists.playlists.collectAsState()
    val saved by playlists.albums.collectAsState()
    val followed by playlists.artists.collectAsState()
    val smart by smartStore.lists.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val downloaded by SonarApp.downloads.downloaded.collectAsState()

    var shelf by rememberSaveable { mutableStateOf(Shelf.All) }
    var sort by rememberSaveable { mutableStateOf(LibrarySort.Added) }
    var source by rememberSaveable { mutableStateOf(SourceFilter.All) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var creating by rememberSaveable { mutableStateOf(false) }
    var importing by rememberSaveable { mutableStateOf(false) }
    var smartDraft by rememberSaveable(stateSaver = SmartDraft.saver) { mutableStateOf<SmartDraft?>(null) }

    var folders by remember { mutableStateOf<Long?>(null) }
    folders?.let { owner ->
        LibraryFolderSheet(own, owner, onOpenPlaylist) { folders = null }
    }
    val likedTitle = t("Любимые")
    val filter = LibraryFilter(LibraryLogic.shelfFor(shelf, offline), sort, source, if (searching) query else "", offline)
    val downloadedTitle = t("Скачанное")
    // фильтр офлайна читает скачанное «на лету»: ключ — число скачанных, иначе после загрузки плитки не пересчитаются
    val offlineFilter = if (offline) SonarApp.offline.filter else OfflineFilter.all
    val content = remember(filter, liked, own, saved, followed, likedTitle, downloaded, downloadedTitle, smart) {
        LibraryLogic.content(filter, liked, own, saved, followed, likedTitle, downloaded.size, downloadedTitle, offlineFilter, smart)
    }
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = (maxWidth - Sp.gutter * 2).coerceAtLeast(1.dp)
        val columns = libraryColumns(available.value)
        val rows = remember(content, columns) { content.tiles.chunked(columns) }
        val side = (available - GRID_GAP.dp * (columns - 1)) / columns
        LazyColumn(
            state = listState,
            modifier = env.modifier,
            contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
        ) {
            item(key = "bar") {
                Column(Modifier.padding(horizontal = Sp.gutter).padding(top = TopBarTop)) {
                    LibraryTopBar(
                        filter = filter,
                        searching = searching,
                        onSort = { sort = it },
                        onSource = { source = it },
                        onToggleSearch = {
                            searching = !searching
                            if (!searching) query = ""
                        },
                        onCreate = { creating = true },
                        onFolders = { folders = SonarApp.account.ownerGeneration.value },
                        onCreateSmart = { smartDraft = SmartDraft.blank },
                        onImportFromServices = if (importSheet != null && !offline) ({ importing = true }) else null,
                        onImportByLink = if (onImportByLink != null && !offline) onImportByLink else null,
                    )
                    if (searching) LibrarySearchField(query, { query = it }, Modifier.padding(top = Sp.s3))
                }
            }
            item(key = "tabs") {
                ShelfTabs(LibraryLogic.shelves(offline), filter.shelf, { shelf = it }, Modifier.padding(top = TabsTop))
            }
            items(rows.size, key = { rows[it].first().key }) { index ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Sp.gutter).padding(top = if (index == 0) GridTop else ROW_GAP.dp),
                    horizontalArrangement = Arrangement.spacedBy(GRID_GAP.dp),
                ) {
                    for (tile in rows[index]) {
                        TileFor(tile, side, TileData(liked, downloaded, offline, offlineFilter), onOpenLiked, onOpenDownloaded, onOpenPlaylist, onOpenSmart, onOpenAlbum, onOpenArtist)
                    }
                }
            }
            content.empty?.let { kind -> item(key = "empty") { EmptyLibrary(kind, Modifier.padding(horizontal = Sp.gutter)) } }
            if (servicePlaylists != null && !offline && (filter.shelf == Shelf.All || filter.shelf == Shelf.Playlists)) {
                item(key = "service-playlists") { servicePlaylists(filter.shelf, filter.query) }
            }
        }
    }

    if (importing && importSheet != null) importSheet { importing = false }

    smartDraft?.let { draft -> SmartEditorSheet(draft = draft, onDone = onOpenSmart, onDismiss = { smartDraft = null }) }

    if (creating) {
        NameDialog(
            title = t("Новый плейлист"),
            message = t("Добавляй треки через меню трека: «Добавить в плейлист»."),
            initial = PlaylistMath.freeName(t("Новый плейлист"), own.map { it.name }),
            confirmLabel = t("Создать"),
            onConfirm = { name ->
                creating = false
                playlists.create(name)?.let { id -> onOpenPlaylist(id, PlaylistMath.cleanName(name).orEmpty()) }
            },
            onDismiss = { creating = false },
        )
    }
}

/** Что плиткам нужно знать для подписи: Любимые, скачанное и офлайн-фильтр. */
private class TileData(val liked: List<Track>, val downloaded: List<Track>, val offline: Boolean, val filter: OfflineFilter) {
    fun line(list: List<Track>) = LibraryLogic.countLine(list, offline, filter)
}

@Composable
private fun TileFor(
    tile: LibraryTileItem,
    side: Dp,
    data: TileData,
    onOpenLiked: () -> Unit,
    onOpenDownloaded: () -> Unit,
    onOpenPlaylist: (String, String) -> Unit,
    onOpenSmart: (String) -> Unit,
    onOpenAlbum: (LibraryAlbum) -> Unit,
    onOpenArtist: (LibraryArtist) -> Unit,
) {
    when (tile) {
        LibraryTileItem.Liked -> LibraryTile(t("Любимые"), data.line(data.liked), side, onOpenLiked) { IconArt(R.drawable.ic_heart_fill, side) }
        LibraryTileItem.Downloaded -> LibraryTile(t("Скачанное"), tracksCount(data.downloaded.size), side, onOpenDownloaded) {
            PlaylistCollage(Covers.collage(data.downloaded), side, TILE_RADIUS.dp)
        }
        is LibraryTileItem.Playlist -> {
            val playlist = tile.playlist
            val count = data.line(playlist.tracks)
            val subtitle = if (playlist.hidden) count + " · " + t("скрыт") else count
            LibraryTile(playlist.name, subtitle, side, { onOpenPlaylist(playlist.id, playlist.name) }) {
                PlaylistCollage(playlist.covers, side, TILE_RADIUS.dp)
            }
        }
        is LibraryTileItem.Smart -> {
            val def: SmartPlaylistDef = tile.def
            val subtitle = if (def.parsed == null) t("Правила не читаются") else t("Умный плейлист")
            LibraryTile(def.name, subtitle, side, { onOpenSmart(def.id) }) { IconArt(R.drawable.ic_sliders_fill, side) }
        }
        is LibraryTileItem.AlbumTile -> LibraryTile(tile.album.title, tile.album.artist, side, { onOpenAlbum(tile.album) }) {
            CoverImage(tile.album.cover, side, TILE_RADIUS.dp)
        }
        is LibraryTileItem.ArtistTile -> {
            val artist = tile.artist
            val subtitle = if (artist.followed) t("Вы подписаны") else t("{tracks} в Любимых", mapOf("tracks" to tracksCount(artist.count)))
            LibraryTile(artist.name, subtitle, side, { onOpenArtist(artist) }) {
                CoverImage(artist.avatar ?: artist.cover, side, side / 2)
            }
        }
    }
}

/** Плитка: квадрат-обложка стороной [side], название и подпись. */
@Composable
private fun LibraryTile(title: String, subtitle: String, side: Dp, onClick: () -> Unit, art: @Composable () -> Unit) {
    Column(Modifier.width(side).pressable(scale = 0.96f, onClick = onClick), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(Modifier.padding(bottom = 6.dp)) { art() }
        Text(
            text = title,
            style = TypeScale.body.style(FontWeight.Medium),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Любимые и умные плейлисты: значок в углу поверхности (на iPhone — значок вместо обложки). */
@Composable
private fun IconArt(@DrawableRes icon: Int, side: Dp) {
    Box(
        Modifier.size(side).clip(RoundedCornerShape(TILE_RADIUS.dp)).background(Theme.raised.copy(alpha = ART_ALPHA)),
        contentAlignment = Alignment.BottomStart,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = Theme.text,
            modifier = Modifier.padding(HeartInset).size(HeartIcon),
        )
    }
}

/** Пусто на вкладке: причина — и там, где есть что сделать, подсказка куда идти. */
@Composable
private fun EmptyLibrary(kind: LibraryEmpty, modifier: Modifier = Modifier) {
    val (icon, text) = when (kind) {
        LibraryEmpty.Artists -> R.drawable.ic_user to t("Здесь появятся артисты из Любимых и те, на кого ты подписан")
        LibraryEmpty.Albums -> R.drawable.ic_album to t("Здесь появятся сохранённые альбомы и альбомы треков из Любимых")
        LibraryEmpty.NothingFound -> R.drawable.ic_search to t("Ничего не нашлось")
    }
    HintCard(icon, text, modifier.padding(top = Sp.s2))
}
