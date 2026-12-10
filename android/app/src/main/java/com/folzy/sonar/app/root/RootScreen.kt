package com.folzy.sonar.app.root

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.share.SharedListInbox
import com.folzy.sonar.app.nav.NavController
import com.folzy.sonar.app.nav.NavHost
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.Route
import com.folzy.sonar.app.nav.isFullScreen
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.importer.CoreImportBackend
import com.folzy.sonar.core.providers.myPlaylists
import com.folzy.sonar.features.account.AuthGateScreen
import com.folzy.sonar.features.home.HomeScreen
import com.folzy.sonar.features.library.AlbumScreen
import com.folzy.sonar.features.library.ArtistScreen
import com.folzy.sonar.features.library.ImportScreen
import com.folzy.sonar.features.library.LibraryTab
import com.folzy.sonar.features.library.LikedScreen
import com.folzy.sonar.features.library.MusicPageBackend
import com.folzy.sonar.features.library.PageCache
import com.folzy.sonar.features.library.PlaylistScreen
import com.folzy.sonar.features.library.ServiceListsCache
import com.folzy.sonar.features.library.ServicePlaylistScreen
import com.folzy.sonar.features.library.SharedListScreen
import com.folzy.sonar.features.library.SmartPlaylistScreen
import com.folzy.sonar.features.menus.TrackMenuHost
import com.folzy.sonar.features.offline.DownloadedScreen
import com.folzy.sonar.features.offline.OfflineHome
import com.folzy.sonar.features.offline.OfflinePill
import com.folzy.sonar.features.offline.OfflineSuggestBanner
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.features.player.EqualizerSheet
import com.folzy.sonar.features.player.FullPlayerScreen
import com.folzy.sonar.features.player.LyricsPane
import com.folzy.sonar.features.player.SoundSheet
import com.folzy.sonar.features.search.MusicSearchBackend
import com.folzy.sonar.features.search.PrefsSearchStore
import com.folzy.sonar.features.search.SearchController
import com.folzy.sonar.features.search.SearchScreen
import com.folzy.sonar.features.settings.ServicesScreen
import com.folzy.sonar.features.settings.SettingsScreen
import com.folzy.sonar.features.settings.PrivacyScreen
import com.folzy.sonar.features.account.SonarDeepScreen
import com.folzy.sonar.features.settings.StorageScreen
import com.folzy.sonar.core.update.UpdateRelease
import com.folzy.sonar.features.update.UpdatePopup
import com.folzy.sonar.features.update.UpdateScreen
import com.folzy.sonar.features.update.UpdatesSettingsScreen
import com.folzy.sonar.features.settings.TasteScreen
import com.folzy.sonar.features.settings.rememberServicesController
import com.folzy.sonar.features.stats.RecapScreen
import com.folzy.sonar.features.stats.StatsScreen
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.collectMiniState
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Корневой экран: контент выбранной вкладки + нижняя панель (BottomChrome). Порт RootView iPhone (низ экрана,
// IOS_COMPACT Э4). «Назад» на корне вкладки — системное (закрыть приложение): BackHandler включён, только когда есть что
// закрывать (вложенный экран). Вложенный экран без мини-плеера прячет панель целиком — как на iPhone.

/** Сколько затемнение под панелью заходит выше неё (BottomFade на iPhone). */
private const val FADE_REACH = 28f
private const val FADE_ALPHA = 0.92f

/** Зазор между капсулой «Офлайн» и нижней панелью (`chromeHeight + 10` iPhone). */
private const val OFFLINE_PILL_GAP = 10f
private const val UPDATE_POPUP_GAP = 10f

/** Запас под последней строкой списка сверх панели — как `rootListInset` iPhone (`+ 30`): строка не прячется под затемнением. */
private const val LIST_BOTTOM_RESERVE = 30f
private val ChromeHeightSpec = spring<Float>(dampingRatio = 0.84f, stiffness = 220f)

/** Состояние панели для Compose: логика — неизменяемый [ChromeState], здесь она лежит в `mutableStateOf`. */
@Stable
class ChromeController(initial: ChromeState = ChromeState()) {
    var state by mutableStateOf(initial)
        private set

    /** Сколько раз просили «к началу» (тап по текущей вкладке); корень вкладки следит за счётчиком. */
    var toTopRequests by mutableIntStateOf(0)
        private set

    fun scrolled(offsetDp: Float) {
        state = state.scrolled(offsetDp)
    }

    /** Корень вкладки показывает вложенный экран: панель перестаёт сворачиваться (`ChromeState.nested`). */
    fun setNested(value: Boolean) {
        state = state.withNested(value)
    }

    fun tapped(tab: Tab, hasMini: Boolean) {
        val result = state.tapped(tab, hasMini)
        state = result.state
        if (result.toTop) toTopRequests++
    }

    companion object {
        /** Переживает смену конфигурации и смерть процесса: сохраняется только выбранная вкладка. */
        val Saver: Saver<ChromeController, String> = Saver(
            save = { it.state.tab.name },
            restore = { name -> ChromeController(ChromeState(tab = Tab.entries.firstOrNull { it.name == name } ?: Tab.home)) },
        )
    }
}

/**
 * Корень приложения. Вход обязателен (как `RootView` на iPhone): пока сервер включён, отвечает, а входа нет
 * (`AccountStore.gateRequired`), вместо приложения — ворота входа. Офлайн-режима на Android ещё нет (A7).
 * @param player плеер: из него мини-плеер (нет трека — мини-плеера нет, панель не сворачивается) и действия.
 */
@Composable
fun RootScreen(player: PlayerController, modifier: Modifier = Modifier) {
    val account = SonarApp.account
    val gateRequired by account.gateRequired.collectAsState()
    if (gateRequired) {
        AuthGateScreen(account, modifier)
    } else {
        RootContent(player, modifier)
    }
}

@Composable
private fun RootContent(player: PlayerController, modifier: Modifier = Modifier) {
    val mini = player.collectMiniState()
    val chrome = rememberSaveable(saver = ChromeController.Saver) { ChromeController() }
    val nav = rememberSaveable(saver = NavController.Saver) { NavController() }
    val state = chrome.state
    val tab = state.tab
    val hasMini = mini != null
    val nested = nav.stacks.isNested(tab)
    // итоги — на весь экран: ни нижней панели, ни полосы фона под часами (шапку и крестик рисует сам экран)
    val fullScreen = nav.stacks.top(tab).route.isFullScreen
    // полный плеер — слой поверх всего (A5): тап по мини-плееру открывает, ⌄ / свайп вниз / «назад» закрывают
    var playerOpen by rememberSaveable { mutableStateOf(false) }
    val collapsed = state.isCollapsed(hasMini)
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val chromeHeight by animateFloatAsState(
        ChromeLayout.visibleHeight(hasMini, collapsed, state.nested), ChromeHeightSpec, label = "chrome-height",
    )
    val chromeOffset = chromeHeight.dp + ChromeLayout.EDGE_PADDING.dp + navBottom

    LaunchedEffect(tab, nested) { chrome.setNested(nested) }
    val offlineOn by SonarApp.offline.state.collectAsState()
    val suggestOffline by SonarApp.offline.suggesting.collectAsState()
    val rootContext = LocalContext.current
    // сообщения очереди «Скачать» («Нет места», «Нет доступа к сети» …) — тостом; прочитанное хранилище забывает
    val downloadMessage by SonarApp.downloads.message.collectAsState()
    LaunchedEffect(downloadMessage) {
        val text = downloadMessage ?: return@LaunchedEffect
        toast(rootContext, text)
        SonarApp.downloads.consumeMessage()
    }
    // «назад» на вложенном экране закрывает его; на корне — системное (выйти из приложения)
    BackHandler(enabled = nested && !playerOpen) { nav.pop(tab) }
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    // ссылка на плейлист (`sonar://playlist/<код>`, `try-sonar.ru/p/<код>`) открывает экран поверх текущей вкладки, как `DeepLink` iPhone
    val sharedCode by SharedListInbox.pending.collectAsState()
    LaunchedEffect(sharedCode) {
        val code = sharedCode ?: return@LaunchedEffect
        playerOpen = false
        nav.push(tab, Route.SharedList(code))
        SharedListInbox.take(code)
    }

    val pages = rememberPages()
    val serviceLists = rememberServiceLists()
    LaunchedEffect(nav.stacks) {
        pages.cache.retain(nav.stacks.liveIds())
        serviceLists.retain(nav.stacks.liveIds())
    }
    val search = rememberSearch()
    val searchContext = t("Поиск")
    val services = rememberServicesController()
    // ссылка играющего трека — строки списков подсвечивают его; без `distinctUntilChanged` каждый кадр прогресса будил бы списки
    val currentRef = remember(player) { player.state.map { it.current?.ref }.distinctUntilChanged() }

    // один хост меню трека на всё приложение: строки списков открывают его через `LocalTrackMenu`
    TrackMenuHost(
        library = SonarApp.library,
        playlists = SonarApp.playlists,
        // переход из меню полного плеера: сначала закрыть плеер, иначе экран откроется под ним
        onOpenArtist = { playerOpen = false; nav.push(tab, Route.Artist(it.ref, it.name)) },
        onOpenAlbum = { playerOpen = false; nav.push(tab, Route.Album(it.ref, it.title)) },
        onPlayNext = player::playNext,
        onAddToQueue = player::addToQueue,
    ) {
        Box(modifier.fillMaxSize().background(Theme.background)) {
            // ‹ в шапке — то же, что системная «назад»: экран с локальным состоянием («Все треки» исполнителя) закроет только его
            NavHost(tab = tab, stacks = nav.stacks, onBack = { backDispatcher?.onBackPressed() ?: nav.pop(tab) }) { entry, topPadding ->
                val density = LocalDensity.current.density
                val connection = remember(entry.id, density) { ScrollOffsetConnection(density, chrome::scrolled) }
                val env = PageEnv(
                    padding = PaddingValues(top = topPadding, bottom = chromeOffset + LIST_BOTTOM_RESERVE.dp),
                    modifier = Modifier.nestedScroll(connection),
                    active = entry.id == nav.stacks.top(tab).id,
                    toTopRequests = chrome.toTopRequests,
                    onAtTop = connection::reset,
                )
                when (val route = entry.route) {
                    Route.Home -> if (offlineOn) {
                        OfflineHome(
                            player = player,
                            currentRef = currentRef,
                            env = env,
                            onOpenLiked = { nav.push(tab, Route.Liked) },
                            onOpenDownloaded = { nav.push(tab, Route.Downloaded) },
                        )
                    } else {
                        HomeScreen(
                            player = player,
                            env = env,
                            onOpenAlbum = { ref, title -> nav.push(tab, Route.Album(ref, title)) },
                            onOpenArtist = { ref, name -> nav.push(tab, Route.Artist(ref, name)) },
                            onOpenRecap = { nav.push(tab, Route.Recap(it)) },
                        )
                    }
                    Route.Library -> LibraryTab(
                        library = SonarApp.library,
                        playlists = SonarApp.playlists,
                        services = serviceLists,
                        env = env,
                        onOpenLiked = { nav.push(tab, Route.Liked) },
                        onOpenDownloaded = { nav.push(tab, Route.Downloaded) },
                        onOpenPlaylist = { id, name -> nav.push(tab, Route.Playlist(id, name)) },
                        onOpenSmart = { nav.push(tab, Route.SmartPlaylist(it)) },
                        onOpenAlbum = { nav.push(tab, Route.Album(it.ref, it.title)) },
                        onOpenArtist = { nav.push(tab, Route.Artist(it.ref, it.name)) },
                        onOpenServicePlaylist = { nav.push(tab, Route.ServicePlaylist(it.ref, it.title)) },
                        onConnectService = { nav.push(tab, Route.Services) },
                        onImportByLink = { nav.push(tab, Route.Import) },
                    )
                    is Route.ServicePlaylist -> ServicePlaylistScreen(
                        model = remember(entry.id) { serviceLists.page(entry.id, route.ref) },
                        ref = route.ref,
                        title = route.title,
                        store = SonarApp.playlists,
                        currentRef = currentRef,
                        env = env,
                        onPlay = player::play,
                        onOpenPlaylist = { id, name -> nav.push(tab, Route.Playlist(id, name)) },
                    )
                    Route.Import -> ImportScreen(
                        session = remember(entry.id) { serviceLists.import(entry.id) },
                        store = SonarApp.playlists,
                        env = env,
                        onOpenPlaylist = { id, name ->
                            nav.pop(tab)
                            nav.push(tab, Route.Playlist(id, name))
                        },
                        onSearch = { query ->
                            search.setQuery(query, immediately = true)
                            nav.pop(tab)
                            chrome.tapped(Tab.search, hasMini)
                        },
                    )
                    is Route.SharedList -> SharedListScreen(
                        code = route.code,
                        store = SonarApp.playlists,
                        api = (rootContext.applicationContext as SonarApp).apiClient,
                        currentRef = currentRef,
                        env = env,
                        onPlay = player::play,
                        onOpenPlaylist = { id, name -> nav.push(tab, Route.Playlist(id, name)) },
                    )
                    Route.Liked -> LikedScreen(
                        store = SonarApp.library,
                        currentRef = currentRef,
                        env = env,
                        onPlay = player::play,
                    )
                    Route.Downloaded -> DownloadedScreen(
                        currentRef = currentRef,
                        env = env,
                        onPlay = player::play,
                        onClose = { nav.pop(tab) },
                    )
                    is Route.Playlist -> PlaylistScreen(
                        store = SonarApp.playlists,
                        id = route.id,
                        name = route.name,
                        currentRef = currentRef,
                        env = env,
                        onPlay = player::play,
                        onClose = { nav.pop(tab) },
                    )
                    is Route.SmartPlaylist -> SmartPlaylistScreen(
                        id = route.id,
                        currentRef = currentRef,
                        env = env,
                        onPlay = player::play,
                        onOpenPlaylist = { id, name -> nav.push(tab, Route.Playlist(id, name)) },
                        onClose = { nav.pop(tab) },
                    )
                    Route.Search -> SearchScreen(
                        controller = search,
                        env = env,
                        onOpenArtist = { nav.push(tab, Route.Artist(it.ref, it.name)) },
                        onOpenAlbum = { nav.push(tab, Route.Album(it.ref, it.title)) },
                        onOpenServices = { nav.push(tab, Route.Services) },
                        onPlay = { tracks, index -> player.play(tracks, index, searchContext) },
                    )
                    is Route.Artist -> ArtistScreen(
                        model = remember(entry.id) { pages.cache.artist(entry.id, route.ref) },
                        ref = route.ref,
                        name = route.name,
                        env = env,
                        onOpenAlbum = { nav.push(tab, Route.Album(it.ref, it.title)) },
                        onOpenArtist = { nav.push(tab, Route.Artist(it.ref, it.name)) },
                        onPlay = player::play,
                        currentRef = currentRef,
                    )
                    is Route.Album -> AlbumScreen(
                        model = remember(entry.id) { pages.cache.album(entry.id, route.ref) },
                        title = route.title,
                        env = env,
                        onPlay = player::play,
                    )
                    Route.Settings -> SettingsScreen(
                        onOpenServices = { nav.push(tab, Route.Services) },
                        onOpenStats = { nav.push(tab, Route.Stats) },
                        onOpenTaste = { nav.push(tab, Route.Taste) },
                        onOpenPrivacy = { nav.push(tab, Route.Privacy) },
                        onOpenSubscription = { nav.push(tab, Route.Subscription) },
                        onOpenStorage = { nav.push(tab, Route.Storage) },
                        onOpenUpdates = { nav.push(tab, Route.Updates) },
                        contentPadding = env.padding,
                        modifier = env.modifier,
                    )
                    Route.Storage -> StorageScreen(contentPadding = env.padding, modifier = env.modifier)
                    Route.Updates -> UpdatesSettingsScreen(
                        onOpenUpdate = { nav.push(tab, Route.Update) },
                        contentPadding = env.padding,
                        modifier = env.modifier,
                    )
                    Route.Update -> UpdateScreen(contentPadding = env.padding, modifier = env.modifier)
                    Route.Services -> ServicesScreen(controller = services, contentPadding = env.padding, modifier = env.modifier)
                    Route.Stats -> StatsScreen(
                        currentRef = currentRef,
                        env = env,
                        onPlay = player::play,
                        onOpenArtist = { ref, name -> nav.push(tab, Route.Artist(ref, name)) },
                        onOpenRecap = { nav.push(tab, Route.Recap(it)) },
                    )
                    Route.Privacy -> PrivacyScreen(contentPadding = env.padding, modifier = env.modifier)
                    Route.Subscription -> SonarDeepScreen(contentPadding = env.padding, modifier = env.modifier)
                    Route.Taste -> TasteScreen(onPlayMix = player::playMyWave, contentPadding = env.padding, modifier = env.modifier)
                    is Route.Recap -> RecapScreen(ref = route.ref, player = player, onBack = { nav.pop(tab) })
                }
            }

            // под панелью — затемнение к низу: строки списка не торчат между мини-плеером и краем
            if (!fullScreen) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(chromeOffset + FADE_REACH.dp)
                        .background(Brush.verticalGradient(listOf(Theme.background.copy(alpha = 0f), Theme.background.copy(alpha = FADE_ALPHA)))),
                )
            }

            // полоса фона под часами: строки списка не просвечивают сквозь строку состояния (`statusBarBackdrop` iPhone —
            // плоский `Theme.background`, без градиента)
            if (!fullScreen) {
                Box(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(WindowInsets.statusBars.asPaddingValues().calculateTopPadding())
                        .background(Theme.background),
                )
            }

            // на вложенном экране без мини-плеера панели нет (как на iPhone: opacity 0 и сдвиг вниз)
            AnimatedVisibility(
                visible = !(nested && !hasMini) && !fullScreen,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = fadeIn() + slideInVertically { it / 2 },
                exit = fadeOut() + slideOutVertically { it / 2 },
            ) {
                BottomChrome(
                    selected = tab,
                    collapsed = collapsed,
                    mini = mini,
                    onTab = { tapped ->
                        // повторный тап по активной вкладке с вложенным экраном — к её корню, а не «к началу» списка
                        if (tapped == tab && nested) nav.popToRoot(tab) else chrome.tapped(tapped, hasMini)
                    },
                    onMiniOpen = { playerOpen = true },
                    onMiniToggleLike = player::toggleLike,
                    onMiniTogglePlay = player::toggle,
                    modifier = Modifier.padding(bottom = navBottom + ChromeLayout.EDGE_PADDING.dp),
                )
            }

            // офлайн-режим включён — капсула «Офлайн» над нижней панелью, тап выключает (там же, где на iPhone)
            AnimatedVisibility(
                visible = offlineOn && !(nested && !hasMini) && !fullScreen,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = Sp.gutter, bottom = chromeOffset + OFFLINE_PILL_GAP.dp),
                enter = fadeIn() + scaleIn(initialScale = 0.9f),
                exit = fadeOut() + scaleOut(targetScale = 0.9f),
            ) { OfflinePill() }

            // фоновая проверка нашла новую сборку — всплывашка над нижней панелью; на самих экранах обновления её нет
            val updatePopup by SonarApp.updates.popup.collectAsState()
            val onUpdateScreen = nav.stacks.top(tab).route.let { it == Route.Update || it == Route.Updates }
            AnimatedVisibility(
                visible = updatePopup != null && !fullScreen && !onUpdateScreen && !(nested && !hasMini),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = Sp.gutter)
                    .padding(bottom = chromeOffset + UPDATE_POPUP_GAP.dp),
                enter = fadeIn() + slideInVertically { it / 2 },
                exit = fadeOut() + slideOutVertically { it / 2 },
            ) {
                // при уходе всплывашки значение в потоке уже `null`: рисуем последнее, пока идёт анимация выхода
                val shown = remember { mutableStateOf<UpdateRelease?>(null) }
                updatePopup?.let { shown.value = it }
                shown.value?.let { release ->
                    UpdatePopup(
                        release = release,
                        onLater = SonarApp.updates::dismissPopup,
                        onDetails = {
                            SonarApp.updates.dismissPopup()
                            nav.push(tab, Route.Update)
                        },
                        onUpdate = {
                            SonarApp.updates.dismissPopup()
                            SonarApp.installer.start(release)
                            nav.push(tab, Route.Update)
                        },
                    )
                }
            }

            // полный плеер поверх панели; закрытие — в `FullPlayerScreen` (⌄, смахивание вниз, «назад»)
            AnimatedVisibility(
                visible = playerOpen && hasMini,
                enter = slideInVertically { it },
                exit = slideOutVertically { it },
            ) {
                FullPlayerScreen(
                    player = player,
                    onClose = { playerOpen = false },
                    lyricsContent = { textModifier -> LyricsPane(player, textModifier) },
                    soundSheet = { dismiss -> SoundAndEqualizer(player, dismiss) },
                )
            }

            // пропала сеть — предложить офлайн-режим; сам режим не включается
            AnimatedVisibility(
                visible = suggestOffline,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(horizontal = Sp.s4, vertical = Sp.s2),
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
            ) { OfflineSuggestBanner() }
        }
    }
}

/** Лист «Звук»; «Эквалайзер» в нём меняет лист на эквалайзер (на iOS — лист поверх листа). */
@Composable
private fun SoundAndEqualizer(player: PlayerController, onDismiss: () -> Unit) {
    var equalizer by remember { mutableStateOf(false) }
    if (equalizer) EqualizerSheet(onDismiss = onDismiss)
    else SoundSheet(player, onOpenEqualizer = { equalizer = true }, onDismiss = onDismiss)
}

/** Модели страниц исполнителя и альбома: живут, пока запись есть в стеке, переживают переключение вкладок. */
private class Pages(val cache: PageCache)

@Composable
private fun rememberPages(): Pages {
    val scope = rememberCoroutineScope()
    return remember { Pages(PageCache(scope, MusicPageBackend(SonarApp.music))) }
}

/** Плейлисты сервисов, их страницы и переносы: живут, пока запись есть в стеке. */
@Composable
private fun rememberServiceLists(): ServiceListsCache {
    val scope = rememberCoroutineScope()
    return remember { ServiceListsCache(scope, CoreImportBackend(SonarApp.music)) { SonarApp.music.myPlaylists() } }
}

/** Поиск живёт в корне: строка, результаты и история не пропадают от push и смены вкладки. */
@Composable
private fun rememberSearch(): SearchController {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var savedQuery by rememberSaveable { mutableStateOf("") }
    val controller = remember {
        SearchController(scope, MusicSearchBackend(SonarApp.music), PrefsSearchStore(context), SonarApp.music.status).also {
            if (savedQuery.isNotEmpty()) it.setQuery(savedQuery, immediately = true)
        }
    }
    val query = controller.state.collectAsState().value.query
    LaunchedEffect(query) { savedQuery = query }
    return controller
}

/** Смещение прокрутки из дельт, которые потратил список (в dp); новая вкладка — новый счёт с нуля. */
internal class ScrollOffsetConnection(
    private val density: Float,
    private val onOffset: (Float) -> Unit,
) : NestedScrollConnection {
    private var offset = 0f

    /** Список вернулся к началу (в том числе программной прокруткой, мимо nested scroll): счёт с нуля. */
    fun reset() {
        offset = 0f
        onOffset(0f)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (consumed.y == 0f) return Offset.Zero
        offset = ScrollOffset.advance(offset, consumed.y)
        onOffset(offset / density)
        return Offset.Zero
    }
}

// Превью без SonarApp: сам RootScreen берёт из него поиск и страницы, поэтому рисуем только нижнюю панель.
@Preview(widthDp = 360, heightDp = 720, showBackground = true, backgroundColor = 0xFF0E0E0E)
@Composable
private fun RootScreenPreview() {
    val mini = MiniPlayerState(
        title = "Demo track", artist = "Demo artist", isPlaying = true, isLiked = false, progress = { 0.4f },
    )
    SonarTheme {
        Box(Modifier.fillMaxSize().background(Theme.background)) {
            BottomChrome(
                selected = Tab.home,
                collapsed = false,
                mini = mini,
                onTab = {},
                onMiniOpen = {},
                onMiniToggleLike = {},
                onMiniTogglePlay = {},
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}
