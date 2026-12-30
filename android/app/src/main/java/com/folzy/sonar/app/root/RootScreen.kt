package com.folzy.sonar.app.root

import com.folzy.sonar.ui.components.CoverMotion
import com.folzy.sonar.ui.components.LocalCoverMotion
import com.folzy.sonar.ui.components.CoverTransfer
import com.folzy.sonar.ui.components.coverRoot
import com.folzy.sonar.Action
import com.folzy.sonar.core.providers.playable
import com.folzy.sonar.Actions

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
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.share.SharedListInbox
import com.folzy.sonar.app.nav.NavController
import com.folzy.sonar.app.nav.NavHost
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.Route
import com.folzy.sonar.app.nav.action
import com.folzy.sonar.app.nav.isFullScreen
import com.folzy.sonar.core.community.GroupId
import com.folzy.sonar.core.home.ReleaseLink
import com.folzy.sonar.core.home.ReleaseLinkInbox
import com.folzy.sonar.core.home.ReleaseNotifier
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.importer.ImportCheckpoint
import com.folzy.sonar.core.onboarding.OnboardingCore
import com.folzy.sonar.core.providers.myPlaylists
import com.folzy.sonar.features.home.HomeScreen
import com.folzy.sonar.features.library.AlbumScreen
import com.folzy.sonar.features.library.ArtistScreen
import com.folzy.sonar.features.library.ImportScreen
import com.folzy.sonar.features.library.LibraryTab
import com.folzy.sonar.features.home.CapsuleScreen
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
import com.folzy.sonar.features.community.CommunityScreen
import com.folzy.sonar.features.community.GroupChatScreen
import com.folzy.sonar.features.friends.FriendsScreen
import com.folzy.sonar.features.friends.SuggestionOverlay
import com.folzy.sonar.features.friends.UserProfileScreen
import com.folzy.sonar.features.social.MessagesScreen
import com.folzy.sonar.features.social.RoomsScreen
import com.folzy.sonar.features.social.ThreadScreen
import com.folzy.sonar.features.offline.OfflinePill
import com.folzy.sonar.features.offline.OfflineSuggestBanner
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.features.onboarding.OnboardingFlow
import com.folzy.sonar.features.onboarding.OnboardingFlowLogic
import com.folzy.sonar.features.shortcuts.PlayLinkHost
import com.folzy.sonar.features.onboarding.OnboardingOffer
import com.folzy.sonar.features.onboarding.OnboardingRefreshEffect
import com.folzy.sonar.features.onboarding.OnboardingTips
import com.folzy.sonar.features.onboarding.TipFrames
import com.folzy.sonar.features.player.FullPlayerScreen
import com.folzy.sonar.features.player.ProvidePlayerSurfaces
import com.folzy.sonar.features.player.collectRemoteMiniState
import com.folzy.sonar.features.player.remoteMiniToggle
import com.folzy.sonar.features.player.LyricsPane
import com.folzy.sonar.features.player.SoundSheet
import com.folzy.sonar.features.search.MusicSearchBackend
import com.folzy.sonar.features.search.PrefsSearchStore
import com.folzy.sonar.features.search.SearchHistory
import com.folzy.sonar.features.search.SearchController
import com.folzy.sonar.features.search.restoreFields
import com.folzy.sonar.features.search.SearchScreen
import com.folzy.sonar.features.settings.AppIconScreen
import com.folzy.sonar.features.settings.ServicesScreen
import com.folzy.sonar.features.settings.ChromeOption
import com.folzy.sonar.features.settings.SettingsDetail
import com.folzy.sonar.features.settings.serviceId
import com.folzy.sonar.features.settings.settingsRoute
import com.folzy.sonar.features.settings.SettingsEntry
import com.folzy.sonar.features.player.CoverSwipe
import com.folzy.sonar.features.player.SwipeDirection
import com.folzy.sonar.features.settings.SettingsScreen
import com.folzy.sonar.features.settings.PrivacyScreen
import com.folzy.sonar.features.account.SonarDeepScreen
import com.folzy.sonar.features.account.FreeTestChip
import com.folzy.sonar.core.account.FreeTestMode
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Корневой экран: контент выбранной вкладки + нижняя панель (BottomChrome). Порт RootView iPhone (низ экрана,
// IOS_COMPACT Э4). «Назад» на корне вкладки — системное (закрыть приложение): BackHandler включён, только когда есть что
// закрывать (вложенный экран). Вложенный экран без мини-плеера прячет панель целиком — как на iPhone.

/** Сколько затемнение под панелью заходит выше неё (BottomFade на iPhone). */
private const val FADE_REACH = 28f

/** Зазор между капсулой «Офлайн» и нижней панелью (`chromeHeight + 10` iPhone). */
private const val OFFLINE_PILL_GAP = 10f
private const val UPDATE_POPUP_GAP = 10f
private const val SUGGESTION_GAP = 10f
private const val OFFER_GAP = 8f
private const val ROOM_TOAST_GAP = 10f

/** Запас под последней строкой списка сверх панели — как `rootListInset` iPhone (`+ 30`): строка не прячется под затемнением. */
private const val LIST_BOTTOM_RESERVE = 30f
private val ChromeHeightSpec = spring<Float>(dampingRatio = 0.84f, stiffness = 220f)

/** Логика гистерезиса живёт отдельно от наблюдаемой Compose раскладки. */
@Stable
internal class ChromeController(initial: ChromeState = ChromeState()) {
    private var logical = initial
    var state by mutableStateOf(initial.presentation())
        private set

    private fun update(next: ChromeState) {
        logical = next
        // anchor уезжает почти на каждом кадре скролла; равное видимое состояние не будит корень.
        state = next.presentation()
    }

    /** Сколько раз просили «к началу» (тап по текущей вкладке); корень вкладки следит за счётчиком. */
    var toTopRequests by mutableIntStateOf(0)
        private set

    fun scrolled(offsetDp: Float) {
        update(logical.scrolled(offsetDp))
    }

    /** Корень вкладки показывает вложенный экран: панель перестаёт сворачиваться (`ChromeState.nested`). */
    fun setNested(value: Boolean) {
        update(logical.withNested(value))
    }

    /** Подсказки стоят на настоящем интерфейсе: Главная, панель развёрнута, список к началу (`chrome.select(.home)` iPhone). */
    fun showHome() {
        update(logical.select(Tab.home))
        toTopRequests++
    }

    /**
     * Перейти на вкладку без «к началу» (тост комнат ведёт на «Главную»). На iPhone `router.push(_, on: .home)` вкладку не
     * переключает; на Android переключаем намеренно: экран комнат открывается на «Главной», и человек должен его увидеть.
     */
    fun select(tab: Tab) {
        update(logical.select(tab))
    }

    fun tapped(tab: Tab, hasMini: Boolean) {
        val result = logical.tapped(tab, hasMini)
        update(result.state)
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
 * Корень приложения. Вход обязателен (как `RootView` на iPhone): пока сервер отвечает, а входа нет, и пока вошедший не подключил
 * ни одного сервиса, вместо приложения — поток первого запуска (`OnboardingFlow`: шаг 1 «аккаунт», шаг 2 «первый сервис»).
 * Какой шаг и есть ли он, решает `OnboardingStore.step` (аккаунт, сервер и офлайн-режим ядро читает само); остальные шаги —
 * обычное приложение, а старому аккаунту над панелью — предложение «Показать, что где?»; шаг 3 — подсказки поверх приложения
 * (`OnboardingTips`: корень переводит на Главную и прячет приложение от TalkBack, пока подсказка на экране).
 * @param player плеер: из него мини-плеер (нет трека — мини-плеера нет, панель не сворачивается) и действия.
 */
@Composable
fun RootScreen(player: PlayerController, modifier: Modifier = Modifier) {
    val onboarding = SonarApp.onboarding
    OnboardingRefreshEffect(onboarding)
    val step by onboarding.steps.collectAsState(initial = onboarding.step)
    val flowOpen = OnboardingFlowLogic.isOpen(step)
    // ссылка `sonar://play/…` (ярлык значка, кнопка виджета) ждёт, пока поток первого запуска открыт
    PlayLinkHost(player, flowOpen)
    com.folzy.sonar.features.onboarding.StarterArtistsHost(onboarding)
    if (flowOpen) {
        OnboardingFlow(onboarding, step, modifier)
    } else {
        // Меню трека, карточки, стек и кэши страниц относятся к тому же сеансу, что и выдача.
        val owner = SonarApp.account.ownerGeneration.collectAsState().value
        val profile = SonarApp.account.withCurrentOwner(owner) { SearchHistory.scope(SonarApp.account.user?.id) } ?: return
        key(owner, profile) {
            RootContent(player, owner, profile, tipsOn = step == OnboardingCore.Step.Tips, modifier) { root ->
                when (step) {
                    // плеер, клавиатура, лист меню или всплывашка обновления поверх приложения — слой молчит (`tipsBlocked` iPhone)
                    OnboardingCore.Step.TipsOffer -> if (!root.tipsBlocked) OnboardingOffer(
                        onboarding,
                        Modifier.align(Alignment.BottomCenter).padding(horizontal = Sp.gutter).padding(bottom = root.chromeOffset + OFFER_GAP.dp),
                    )
                    OnboardingCore.Step.Tips -> if (!root.tipsBlocked) OnboardingTips(onboarding, root.chromeOffset)
                    else -> Unit
                }
            }
        }
    }
}

/** Что корень сообщает слою поверх приложения: на сколько выше края стоит нижняя панель и не закрыто ли приложение плеером, клавиатурой, листом меню или всплывашкой обновления. */
private class RootOverlay(private val offsetState: State<Dp>, val tipsBlocked: Boolean) {
    val chromeOffset: Dp get() = offsetState.value
}

/** Отступ читается в measure списка/панели; кадры пружины не перестраивают корень навигации. */
private class ChromePadding(
    private val offset: State<Dp>, private val top: Dp, private val extra: Dp,
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = 0.dp
    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = 0.dp
    override fun calculateTopPadding(): Dp = top
    override fun calculateBottomPadding(): Dp = offset.value + extra
}

@Composable
private fun chromePadding(offset: State<Dp>, top: Dp = 0.dp, extra: Dp = 0.dp): PaddingValues =
    remember(offset, top, extra) { ChromePadding(offset, top, extra) }

@Composable
private fun RootContent(
    player: PlayerController,
    importOwner: Long,
    profile: String,
    tipsOn: Boolean,
    modifier: Modifier = Modifier,
    /** Слой поверх всего приложения (предложение и подсказки первого запуска). */
    overlay: @Composable BoxScope.(RootOverlay) -> Unit = {},
) {
    // играет ПК (пульт) — мини-плеер пульта главнее локального, даже когда локального трека нет
    val localMini = player.collectMiniState()
    val remoteMini = collectRemoteMiniState()
    val presentation = rememberPlayerPresentation(localMini)
    val mini = remoteMini ?: presentation.mini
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
    // AnimatedVisibility сохраняет старую композицию до конца exit. Быстрое повторное
    // открытие из мини-плеера или по ссылке должно получить новый жест с нулевым сдвигом.
    var playerPresentation by rememberSaveable { mutableIntStateOf(0) }
    fun openPlayer() {
        if (!playerOpen) {
            playerPresentation++
            playerOpen = true
        }
    }
    val visible = nav.stacks.top(tab)
    LaunchedEffect(tab, visible.id) { Actions.note(Action.SCREEN, visible.route.action()) }
    LaunchedEffect(playerOpen) { Actions.note(if (playerOpen) Action.PLAYER_OPEN else Action.PLAYER_CLOSE) }
    val collapseAllowed = ChromeOption.Collapse.observe()
    val collapsed = collapseAllowed && state.isCollapsed(hasMini)
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val motionAllowed = com.folzy.sonar.features.player.rememberPlayerMotionAllowed()
    val chromeHeight = animateFloatAsState(
        ChromeLayout.visibleHeight(hasMini, collapsed, state.nested),
        if (motionAllowed) ChromeHeightSpec else snap<Float>(),
        label = "chrome-height",
    )
    val chromeOffset = remember(chromeHeight, navBottom) {
        derivedStateOf { chromeHeight.value.dp + ChromeLayout.EDGE_PADDING.dp + navBottom }
    }

    LaunchedEffect(tab, nested) { chrome.setNested(nested) }
    // подсказки начались («Показать» на предложении, «Показать подсказки снова», новый аккаунт): на Главную, к её началу
    LaunchedEffect(tipsOn) {
        if (!tipsOn) return@LaunchedEffect
        nav.popToRoot(Tab.home)
        chrome.showHome()
    }
    // клавиатура — через derivedStateOf: корень пересчитывается при открытии и закрытии, а не на каждом кадре её анимации
    // рамки элементов под подсказки пишутся только на шаге «подсказки»
    DisposableEffect(tipsOn) {
        TipFrames.record(tipsOn)
        onDispose { TipFrames.record(false) }
    }
    val imeInsets = WindowInsets.ime
    val imeDensity = LocalDensity.current
    val keyboardOpen by remember(imeInsets, imeDensity) { derivedStateOf { imeInsets.getBottom(imeDensity) > 0 } }
    // лист меню трека («В плейлист», таймер сна) — окно поверх приложения; корню о нём сообщает `TrackMenuHost`
    var menuOpen by remember { mutableStateOf(false) }
    // фоновая проверка нашла новую сборку — всплывашка над нижней панелью; на самих экранах обновления её нет
    val updatePopup by SonarApp.updates.popup.collectAsState()
    val onUpdateScreen = nav.stacks.top(tab).route.let { it == Route.Update || it == Route.Updates }
    val updatePopupShown = updatePopup != null && !fullScreen && !onUpdateScreen && !(nested && !hasMini)
    val tipsBlocked = playerOpen || keyboardOpen || menuOpen || updatePopupShown
    // При оттягивании фон остаётся видимым, но TalkBack не активирует кнопки под открытым плеером.
    val behindPlayer = if (playerOpen && hasMini) Modifier.clearAndSetSemantics { } else Modifier
    val behindOverlay = if (tipsOn && !tipsBlocked) Modifier.clearAndSetSemantics { } else behindPlayer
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
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    // ссылка на плейлист (`sonar://playlist/<код>`, `try-sonar.ru/p/<код>`) открывает экран поверх текущей вкладки, как `DeepLink` iPhone
    val sharedCode by SharedListInbox.pending.collectAsState()
    LaunchedEffect(sharedCode) {
        val code = sharedCode ?: return@LaunchedEffect
        playerOpen = false
        nav.push(tab, Route.SharedList(code))
        SharedListInbox.take(code)
    }
    // тап по уведомлению «Новинки исполнителей» (`sonar://album|track/<ref>`): альбом открывается, трек играет — из сохранённой
    // ленты (`ReleaseNotifier`). Ссылку забираем в конце: `take` меняет ключ эффекта и оборвал бы его на середине
    var deferredTrack by remember { mutableStateOf<Pair<String?, com.folzy.sonar.core.model.Track>?>(null) }
    val releaseLink by ReleaseLinkInbox.pending.collectAsState()
    LaunchedEffect(releaseLink) {
        val link = releaseLink ?: return@LaunchedEffect
        when (link.kind) {
            ReleaseLink.Kind.Album -> {
                val title = ReleaseNotifier.albumTitle(rootContext, link.ref)
                playerOpen = false
                nav.push(tab, Route.Album(link.ref, title))
            }
            ReleaseLink.Kind.Track -> {
                val local = SonarApp.offline
                val owner = SonarApp.account.user?.id
                val intent = com.folzy.sonar.playback.PlaybackCommands.intentGeneration
                val track = try {
                    if (local.isOn) local.availableTracks.firstOrNull { it.ref == link.ref }
                    else player.state.value.queue.firstOrNull { it.ref == link.ref && it.available }
                        ?: ReleaseNotifier.track(rootContext, link.ref)
                        ?: SonarApp.music.sharedTrack(link.ref)
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { null }
                val commands = com.folzy.sonar.playback.PlaybackCommands
                fun latest() = ReleaseLinkInbox.pending.value == link && owner == SonarApp.account.user?.id &&
                    intent == commands.intentGeneration
                val current = player.state.value.current?.ref == link.ref && commands.isSettled(link.ref)
                val prepared = if (!current && !commands.sessionProtected() && track != null && track.ref == link.ref && track.available) {
                    try { com.folzy.sonar.playback.prepareSharedAudio(track, owner) }
                    catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                } else null
                if (ReleaseLinkInbox.pending.value != link) return@LaunchedEffect
                if (owner != SonarApp.account.user?.id || intent != com.folzy.sonar.playback.PlaybackCommands.intentGeneration) {
                    ReleaseLinkInbox.take(link)
                    return@LaunchedEffect
                }
                val state = player.state.value
                if (track != null && track.ref == link.ref && track.available && commands.sessionProtected()) {
                    deferredTrack = owner to track
                } else if (current && state.current?.ref == link.ref && commands.isSettled(link.ref)) {
                    if (!state.isPlaying && !state.isLoading) player.toggle()
                    openPlayer()
                } else {
                    val ok = track != null && prepared != null && player.playShared(track, prepared, intent)
                    if (latest()) {
                        if (ok) openPlayer()
                        else if (track != null && track.available && commands.sessionProtected()) deferredTrack = owner to track
                        else toast(rootContext, t("Трек не найден"))
                    }
                }
            }
        }
        ReleaseLinkInbox.take(link)
    }

    // на «Главную» и экран комнат (`router.push(.rooms, on: .home)` iPhone): «Войти» в тосте комнат и тап по карточке
    // приглашения в чате (`AttachmentAction.OpenRoom`). Второй `Route.Rooms` подряд `NavStacks.push` не кладёт
    val openRooms: () -> Unit = {
        playerOpen = false
        chrome.select(Tab.home)
        nav.push(Tab.home, Route.Rooms)
    }
    val openRoomsLatest by rememberUpdatedState(openRooms)
    // хук тоста лежит в `SocialGraph`, комнаты при этом не создаются; снимаем только свой хук
    DisposableEffect(Unit) {
        val hook: () -> Unit = { openRoomsLatest() }
        SonarApp.setRoomOpenHook(hook)
        onDispose { SonarApp.clearRoomOpenHook(hook) }
    }

    // Не создаём RoomLive на старте приложения. Слушаем завершение и при уходе в поиск.
    if (Tab.entries.any { current -> nav.stacks.stack(current).any { it.route == Route.Rooms } }) {
        DisposableEffect(nav) {
            val rooms = SonarApp.rooms
            val finish: () -> Unit = {
                nav.finishRoom { id -> SonarApp.dm.state.value.threads.any { it.id == id } }
            }
            rooms.finishHook = finish
            onDispose { if (rooms.finishHook === finish) rooms.finishHook = null }
        }
    }

    SonarApp.existingRooms?.selection?.let { com.folzy.sonar.features.social.RoomSelectionDialog(it) }

    val pages = rememberPages()
    val serviceLists = rememberServiceLists(profile)
    DisposableEffect(serviceLists, importOwner) {
        onDispose { serviceLists.releaseOwner(importOwner) }
    }
    LaunchedEffect(nav.stacks) {
        pages.cache.retain(nav.stacks.liveIds())
        serviceLists.retain(nav.stacks.liveIds())
    }
    val search = rememberSearch(importOwner, profile)
    val searchContext = t("Поиск")
    val services = rememberServicesController()
    // ссылка играющего трека — строки списков подсвечивают его; без `distinctUntilChanged` каждый кадр прогресса будил бы списки
    val currentRef = remember(player) { player.state.map { it.current?.ref }.distinctUntilChanged() }

    // один хост меню трека на всё приложение: строки списков открывают его через `LocalTrackMenu`
    val coverMotion = remember(motionAllowed, remoteMini != null) {
        if (motionAllowed && remoteMini == null) CoverMotion() else null
    }
    val expandingCover = remember(playerPresentation, coverMotion) { coverMotion?.hop?.full == true }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalCoverMotion provides coverMotion,
        LocalPlayerPresentation provides presentation,
        com.folzy.sonar.features.settings.LocalListPlayer provides player,
    ) {
    ProvidePlayerSurfaces(mini?.coverUrl) {
    TrackMenuHost(
        player = player,
        library = SonarApp.library,
        playlists = SonarApp.playlists,
        // переход из меню полного плеера: сначала закрыть плеер, иначе экран откроется под ним
        onOpenArtist = { playerOpen = false; nav.push(tab, Route.Artist(it.ref, it.name)) },
        onOpenAlbum = { playerOpen = false; nav.push(tab, Route.Album(it.ref, it.title)) },
        onFindVersions = { track ->
            val started = search.findVersions(track)
            if (started) {
                playerOpen = false
                nav.popToRoot(Tab.search)
                chrome.select(Tab.search)
            }
            started
        },
        onPlayNext = player::playNext,
        onAddToQueue = player::addToQueue,
        onOpenChanged = { menuOpen = it },
    ) {
        val linkMenu = com.folzy.sonar.ui.components.LocalTrackMenu.current
        LaunchedEffect(deferredTrack) {
            val (owner, target) = deferredTrack ?: return@LaunchedEffect
            if (owner == SonarApp.account.user?.id) linkMenu?.open(target, null)
            deferredTrack = null
        }
        Box(
            modifier.fillMaxSize().background(Theme.background)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .coverRoot(coverMotion),
        ) {
            // ‹ в шапке — то же, что системная «назад»: экран с локальным состоянием («Все треки» исполнителя) закроет только его
            NavHost(
                tab = tab,
                stacks = nav.stacks,
                onBack = { backDispatcher?.onBackPressed() ?: nav.pop(tab) },
                backEnabled = nested && !playerOpen && !menuOpen,
                onPop = { id -> !playerOpen && !menuOpen && chrome.state.tab == tab && nav.popIfCurrent(tab, id) },
                modifier = behindOverlay,
            ) { entry, topPadding ->
                val density = LocalDensity.current.density
                val connection = remember(entry.id, density) { ScrollOffsetConnection(density, chrome::scrolled) }
                val padding = chromePadding(chromeOffset, top = topPadding, extra = LIST_BOTTOM_RESERVE.dp)
                val activePage = entry.id == nav.stacks.top(tab).id
                val toTopRequests = chrome.toTopRequests
                val env = remember(padding, connection, activePage, toTopRequests) {
                    PageEnv(
                        padding = padding,
                        modifier = Modifier.nestedScroll(connection),
                        active = activePage,
                        toTopRequests = toTopRequests,
                        onAtTop = connection::reset,
                    )
                }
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
                            onOpenFriends = { nav.push(tab, Route.Friends) },
                            onOpenCommunity = { nav.push(tab, Route.Community) },
                            onOpenLiked = { nav.push(tab, Route.Liked) },
                            onOpenCapsule = { nav.push(tab, Route.DailyCapsule) },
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
                    is Route.ServicePlaylist -> key(importOwner) {
                        ServicePlaylistScreen(
                            model = remember(entry.id) { serviceLists.page(entry.id, route.ref, importOwner) },
                            ref = route.ref,
                            title = route.title,
                            store = SonarApp.playlists,
                            currentRef = currentRef,
                            env = env,
                            onPlay = player::play,
                            onOpenPlaylist = { id, name -> nav.push(tab, Route.Playlist(id, name)) },
                        )
                    }
                    Route.Import -> key(importOwner) {
                        ImportScreen(
                            session = remember(entry.id, importOwner) { serviceLists.import(entry.id) },
                            ownerGeneration = importOwner,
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
                    }
                    is Route.SharedList -> key(importOwner) {
                        SharedListScreen(
                            code = route.code,
                            ownerGeneration = importOwner,
                            store = SonarApp.playlists,
                            api = (rootContext.applicationContext as SonarApp).apiClient,
                            currentRef = currentRef,
                            env = env,
                            onPlay = player::play,
                            onOpenPlaylist = { id, name -> nav.push(tab, Route.Playlist(id, name)) },
                        )
                    }
                    Route.DailyCapsule -> CapsuleScreen(
                        player = player,
                        currentRef = currentRef,
                        env = env,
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
                        onPlay = player::playPlaylist,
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
                        onImportCatalog = { url ->
                            nav.push(tab, Route.Import)
                            serviceLists.import(nav.stacks.top(tab).id).start(url)
                        },
                        onPlay = { tracks, index -> player.play(tracks, index, searchContext) },
                        onNext = player::playNext,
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
                        onPlay = player::playPlaylist,
                    )
                    Route.Settings -> SettingsScreen(
                        open = { pane, section -> nav.push(tab, pane.settingsRoute(section)) }, openIcon = { nav.push(tab, Route.AppIcon) }, toTopRequests = env.toTopRequests,
                        contentPadding = env.padding, modifier = env.modifier,
                    )
                    is Route.SettingsPage -> {
                        val only = route.pane.serviceId
                        if (only != null) ServicesScreen(services, env.padding, env.modifier, only = only)
                        else if (route.pane == SettingsEntry.Privacy) PrivacyScreen(
                            onOpenFriends = { nav.push(tab, Route.Friends) }, onOpenRooms = { nav.push(tab, Route.Rooms) },
                            contentPadding = env.padding, modifier = env.modifier, section = route.section)
                        else if (route.pane == SettingsEntry.Storage) StorageScreen(env.padding, env.modifier, section = route.section)
                        else if (route.pane == SettingsEntry.Updates) UpdatesSettingsScreen(
                            { nav.push(tab, Route.Update) }, env.padding, env.modifier, section = route.section)
                        else androidx.compose.runtime.CompositionLocalProvider(
                            LocalSettingsPlayer provides SettingsPlayer(
                                mini = mini,
                                avatar = player.state.value.current?.takeIf { remoteMini == null && it.ref == mini?.trackRef &&
                                    presentation.reupload == null }?.artists?.firstOrNull()?.avatarUrl,
                                open = if (mini?.roomReturn != null) openRooms else ::openPlayer,
                                like = player::toggleLike,
                                play = if (remoteMini != null) ::remoteMiniToggle else ({ player.toggleMini(mini?.roomReturn) }),
                            ),
                        ) {
                            SettingsDetail(route.pane, env.padding, env.modifier, section = route.section, appIcon = { nav.push(tab, Route.AppIcon) },
                                openMini = { nav.push(tab, Route.SettingsPage(com.folzy.sonar.features.settings.SettingsEntry.Mini)) })
                        }
                    }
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
                    Route.AppIcon -> AppIconScreen(contentPadding = env.padding, modifier = env.modifier)
                    Route.Privacy -> PrivacyScreen(
                        onOpenFriends = { nav.push(tab, Route.Friends) },
                        onOpenRooms = { nav.push(tab, Route.Rooms) },
                        contentPadding = env.padding,
                        modifier = env.modifier,
                    )
                    Route.Friends -> FriendsScreen(
                        env = env,
                        player = player,
                        onOpenUser = { nav.push(tab, Route.User(it)) },
                        onOpenMessages = { nav.push(tab, Route.Messages) },
                        modifier = env.modifier,
                    )
                    is Route.User -> UserProfileScreen(
                        username = route.username,
                        env = env,
                        player = player,
                        currentRef = currentRef,
                        onOpenUser = { nav.push(tab, Route.User(it)) },
                        onOpenArtist = { ref, name -> nav.push(tab, Route.Artist(ref, name)) },
                        onSearchArtist = { name ->
                            search.setQuery(name, immediately = true)
                            chrome.tapped(Tab.search, hasMini)
                        },
                        onOpenThread = { nav.push(tab, Route.Thread(it)) },
                        modifier = env.modifier,
                    )
                    Route.Messages -> MessagesScreen(
                        env = env,
                        onOpenThread = { nav.push(tab, Route.Thread(it)) },
                        modifier = env.modifier,
                    )
                    is Route.Thread -> ThreadScreen(
                        env = env,
                        threadId = route.id,
                        player = player,
                        onOpenShared = { nav.push(tab, Route.SharedList(it)) },
                        onOpenRooms = { nav.push(tab, Route.Rooms) },
                        modifier = env.modifier,
                    )
                    Route.Community -> CommunityScreen(
                        env = env,
                        player = player,
                        onOpenGroup = { nav.push(tab, Route.Group(it.raw)) },
                        onOpenThread = { nav.push(tab, Route.Thread(it)) },
                        onOpenUser = { nav.push(tab, Route.User(it)) },
                        onOpenShared = { nav.push(tab, Route.SharedList(it)) },
                        onOpenFriends = { nav.push(tab, Route.Friends) },
                        modifier = env.modifier,
                    )
                    is Route.Group -> GroupChatScreen(
                        env = env,
                        chat = GroupId.safe(route.raw),
                        player = player,
                        onOpenShared = { nav.push(tab, Route.SharedList(it)) },
                        onOpenRooms = { nav.push(tab, Route.Rooms) },
                        modifier = env.modifier,
                    )
                    Route.Rooms -> RoomsScreen(env = env, modifier = env.modifier)
                    Route.Subscription -> SonarDeepScreen(contentPadding = env.padding, modifier = env.modifier)
                    Route.Taste -> TasteScreen(onPlayMix = player::playMyWave, contentPadding = env.padding, modifier = env.modifier)
                    is Route.Recap -> RecapScreen(ref = route.ref, player = player, onBack = { nav.pop(tab) })
                }
            }

            // под панелью — затемнение к низу: строки списка не торчат между мини-плеером и краем
            if (!fullScreen) {
                val fadeTop = Theme.background.copy(alpha = 0f)
                val fadeBottom = Theme.background.copy(alpha = com.folzy.sonar.features.player.chromeFadeAlpha())
                Canvas(Modifier.align(Alignment.BottomCenter).fillMaxSize()) {
                    val height = (chromeOffset.value + FADE_REACH.dp).toPx().coerceIn(0f, size.height)
                    if (height <= 0f) return@Canvas
                    val y = size.height - height
                    drawRect(
                        Brush.verticalGradient(listOf(fadeTop, fadeBottom), startY = y, endY = size.height),
                        topLeft = Offset(0f, y), size = Size(size.width, height),
                    )
                }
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
                        Actions.note(Action.OPEN, when (tapped) {
                            Tab.profile -> Action.PROFILE
                            Tab.home -> Action.HOME
                            Tab.search -> Action.SEARCH
                            Tab.library -> Action.LIBRARY
                        })
                        // повторный тап по активной вкладке с вложенным экраном — к её корню, а не «к началу» списка
                        if (tapped == tab && nested) nav.popToRoot(tab) else chrome.tapped(tapped, hasMini && collapseAllowed)
                    },
                    onMiniOpen = if (mini?.roomReturn != null) openRooms else ({
                        Actions.note(Action.OPEN, Action.PLAYER_OPEN)
                        openPlayer()
                    }),
                    onMiniToggleLike = player::toggleLike,
                    onMiniGesture = if (remoteMini != null || mini?.trackRef == null || mini.roomReturn != null) null else ({ action ->
                        val live = player.state.value
                        if (live.current?.ref != mini.trackRef || live.isRecap || live.pos != mini.queuePosition ||
                            live.timelineEpoch != mini.timelineEpoch || live.queueLayoutEpoch != mini.queueEpoch ||
                            com.folzy.sonar.core.rooms.RoomContext.isRoom(live.context)) false
                        else when {
                            action == "next" && CoverSwipe.hasNeighbor(SwipeDirection.Left, live) -> { player.next(); true }
                            action == "previous" && CoverSwipe.hasNeighbor(SwipeDirection.Right, live) -> {
                                player.jumpToQueueRow(live.pos - 1, live.queueLayoutEpoch)
                                true
                            }
                            action == "like" -> { player.toggleLike(); true }
                            else -> false
                        }
                    }),
                    onMiniNeighbor = if (remoteMini != null || mini?.trackRef == null || mini.roomReturn != null) null else ({ action ->
                        miniSwipeNeighbor(mini, player.state.value, player.liked.value, action)
                    }),
                    onMiniTogglePlay = if (remoteMini != null) ::remoteMiniToggle else ({ player.toggleMini(mini?.roomReturn) }),
                    modifier = Modifier.padding(bottom = navBottom + ChromeLayout.EDGE_PADDING.dp).then(behindOverlay),
                    nested = nested,
                )
            }

            // Dev тестирует как бесплатный пользователь — капсула «Тест Free ×» над панелью справа, тап — выход
            val freeTestOwner by FreeTestMode.owner.collectAsState()
            AnimatedVisibility(
                visible = freeTestOwner != null && freeTestOwner == SonarApp.account.user?.id && !fullScreen,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = Sp.gutter).padding(chromePadding(chromeOffset, extra = OFFLINE_PILL_GAP.dp)).then(behindPlayer),
                enter = fadeIn() + scaleIn(initialScale = 0.9f),
                exit = fadeOut() + scaleOut(targetScale = 0.9f),
            ) { FreeTestChip() }

            // офлайн-режим включён — капсула «Офлайн» над нижней панелью, тап выключает (там же, где на iPhone)
            AnimatedVisibility(
                visible = offlineOn && !(nested && !hasMini) && !fullScreen,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = Sp.gutter).padding(chromePadding(chromeOffset, extra = OFFLINE_PILL_GAP.dp)).then(behindPlayer),
                enter = fadeIn() + scaleIn(initialScale = 0.9f),
                exit = fadeOut() + scaleOut(targetScale = 0.9f),
            ) { OfflinePill() }

            // друг предложил трек — карточка над нижней панелью, по одной (как `SuggestionCard` на iPhone)
            SuggestionOverlay(
                visible = !offlineOn && !updatePopupShown && !keyboardOpen && !fullScreen && !playerOpen,
                player = player,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = Sp.gutter)
                    .padding(chromePadding(chromeOffset, extra = SUGGESTION_GAP.dp)),
            )

            // всплывашка обновления над нижней панелью (условие показа — `updatePopupShown`)
            AnimatedVisibility(
                visible = updatePopupShown,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = Sp.gutter)
                    .padding(chromePadding(chromeOffset, extra = UPDATE_POPUP_GAP.dp)).then(behindPlayer),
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
                enter = when {
                    !motionAllowed -> androidx.compose.animation.EnterTransition.None
                    expandingCover -> fadeIn(androidx.compose.animation.core.tween(175))
                    else -> slideInVertically(androidx.compose.animation.core.tween(260, easing = androidx.compose.animation.core.LinearOutSlowInEasing)) { it }
                },
                exit = if (motionAllowed) {
                    slideOutVertically(androidx.compose.animation.core.tween(210, easing = androidx.compose.animation.core.FastOutLinearInEasing)) { it }
                } else androidx.compose.animation.ExitTransition.None,
            ) {
                key(playerPresentation) {
                    FullPlayerScreen(
                        player = player,
                        onClose = { playerOpen = false },
                        lyricsContent = { textModifier -> LyricsPane(player, textModifier) },
                        speedSheet = { openEqualizer, dismiss -> SoundSheet(player, openEqualizer, dismiss) },
                    )
                }
            }

            CoverTransfer(coverMotion, playerOpen && hasMini, mini?.trackRef)

            // пропала сеть — предложить офлайн-режим; сам режим не включается
            AnimatedVisibility(
                visible = suggestOffline,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(horizontal = Sp.s4, vertical = Sp.s2),
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
            ) { OfflineSuggestBanner() }

            // тост комнат («зовёт тебя в комнату» с «Войти») — над нижней панелью и мини-плеером; поверх карточек и всплывашек.
            // Под полным плеером и итогами его не видно, и таймер не идёт: он покажется и начнёт отсчёт, когда они закроются
            RoomToastHost(
                visible = !fullScreen && !playerOpen,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = Sp.gutter)
                    .padding(chromePadding(chromeOffset, extra = ROOM_TOAST_GAP.dp)),
            )

            overlay(RootOverlay(chromeOffset, tipsBlocked))
        }
    }
    }
    }
}

/** Модели страниц исполнителя и альбома: живут, пока запись есть в стеке, переживают переключение вкладок. */
private class Pages(val cache: PageCache)

@Composable
private fun rememberPages(): Pages {
    val scope = rememberCoroutineScope()
    return remember { Pages(PageCache(scope, MusicPageBackend(SonarApp.music))) }
}

/** Страницы сервиса живут в стеке; общий черновик переноса ограничен текущим сеансом аккаунта. */
@Composable
private fun rememberServiceLists(profile: String): ServiceListsCache {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    return remember(profile) {
        ServiceListsCache(
            scope, SonarApp.playlistImportBackend(SonarApp.account.user?.id),
            currentOwner = { SonarApp.account.ownerGeneration.value },
            checkpoint = ImportCheckpoint(context.noBackupFilesDir, profile),
        ) {
            SonarApp.music.myPlaylists()
        }
    }
}

/** Поиск живёт в корне: строка, результаты и история не пропадают от push и смены вкладки. */
@Composable
private fun rememberSearch(owner: Long, profile: String): SearchController {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var savedQuery by rememberSaveable { mutableStateOf("") }
    var savedOffline by rememberSaveable { mutableStateOf(SonarApp.offline.isOn) }
    val controller = remember {
        SearchController(
            scope, MusicSearchBackend(SonarApp.music), PrefsSearchStore(context, profile), SonarApp.music.status,
            offline = SonarApp.offline.state,
            local = { query ->
                withContext(Dispatchers.Default) {
                    val task = currentCoroutineContext()
                    SonarApp.offline.search(query, hasAudio = { ref ->
                        SonarApp.downloads.localFile(ref)?.isFile == true || SonarApp.waveCache.localFile(ref)?.isFile == true
                    }) { task.ensureActive() }
                }
            },
            withOwner = { edit -> SonarApp.account.withCurrentOwner(owner, edit) },
        ).also {
            if (savedOffline == it.state.value.offline && savedQuery.isNotEmpty()) it.setQuery(savedQuery, immediately = true)
        }
    }
    // Изменения выдачи/статуса загрузки нужны SearchScreen, а не всему корню при смене вкладки.
    LaunchedEffect(controller) {
        controller.state.restoreFields().collect { (query, offline) ->
            savedOffline = offline
            savedQuery = query
        }
    }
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
