package com.folzy.sonar.app.nav

import com.folzy.sonar.Action
import com.folzy.sonar.Actions

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clipToBounds
import com.folzy.sonar.ui.components.ListGlow
import com.folzy.sonar.ui.components.ListGlowSpec
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.features.player.PlayerSurfaceRole
import com.folzy.sonar.features.player.playerSurface
import com.folzy.sonar.features.player.rememberPlayerMotionAllowed
import com.folzy.sonar.features.settings.SettingsEntry
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.root.Tab
import com.folzy.sonar.core.community.GroupId
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.stats.RecapRef
import com.folzy.sonar.features.social.SocialLogic
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Навигация внутри вкладок — порт `Router` iPhone (`ios/Sonar/App/Router.swift`: свой стек на вкладку, `push(_:on:)`,
// ‹ назад). Своя, без androidx.navigation: стек — неизменяемые данные `NavStacks`, их держит `NavController`, а JSON
// в `rememberSaveable` переживает поворот и смерть процесса. Тап по активной вкладке при вложенном экране — к корню.

/** Экран стека. Корень вкладки — тоже маршрут; ссылки на исполнителя и альбом несут `ref` и имя для шапки. */
@Serializable
sealed interface Route {
    /** Корень вкладки «Главная». */
    @Serializable
    data object Home : Route

    @Serializable
    data object Search : Route

    @Serializable
    data class Artist(val ref: String, val name: String) : Route

    @Serializable
    data class Album(val ref: String, val title: String) : Route

    @Serializable
    data object Settings : Route

    @Serializable
    data class SettingsPage(val pane: SettingsEntry, val section: Int = 0) : Route

    @Serializable
    data object Services : Route

    /** Корень вкладки «Медиатека». */
    @Serializable
    data object Library : Route

    /** Любимые. */
    @Serializable
    data object Liked : Route

    @Serializable
    data object DailyCapsule : Route

    /** «Скачанное» из Медиатеки или офлайн-Главной. */
    @Serializable
    data object Downloaded : Route

    /** Профиль → «Хранилище»: скачанное, Wi-Fi, автоскачивание Любимых. */
    @Serializable
    data object Storage : Route

    /** Профиль → «Обновления»: версия, автопроверка, канал, «Что нового». */
    @Serializable
    data object Updates : Route

    /** «Обновление»: текущая → новая версия, «Обновить», что нового. Открывается из «Обновлений» и всплывашки. */
    @Serializable
    data object Update : Route

    /** Свой плейлист; `name` — для шапки, пока плейлист читается из хранилища. */
    @Serializable
    data class Playlist(val id: String, val name: String) : Route

    /** Умный плейлист (правила, треки считаются при открытии); `id` — `sm_…`. */
    @Serializable
    data class SmartPlaylist(val id: String) : Route

    /** Плейлист или альбом сервиса из Медиатеки; `title` — для шапки, пока он читается. */
    @Serializable
    data class ServicePlaylist(val ref: String, val title: String) : Route

    /** Перенос по ссылке. */
    @Serializable
    data object Import : Route

    /** Плейлист или альбом по ссылке `try-sonar.ru/p/<код>` (`sonar://playlist/<код>`); код проверен при открытии. */
    @Serializable
    data class SharedList(val code: String) : Route

    /** Профиль → «Статистика». */
    @Serializable
    data object Stats : Route

    /** Профиль → «Вкус». */
    @Serializable
    data object Taste : Route

    /** Профиль → «Приватность»: кто что видит в профиле, кто может писать и звать в друзья. */
    @Serializable
    data object Privacy : Route

    /** Профиль → «Значок приложения»: выбор значка в лаунчере. */
    @Serializable
    data object AppIcon : Route

    /** Профиль → «Подписка»: Sonar Deep, места, переход к оплате на сайте. */
    @Serializable
    data object Subscription : Route

    /** «Друзья»: поиск по @нику, заявки, список, предложения; открывается с Главной («Все друзья») и из Приватности. */
    @Serializable
    data object Friends : Route

    /** Профиль другого слушателя по @нику; своего заголовка в шапке нет — имя крупно на самом экране. */
    @Serializable
    data class User(val username: String) : Route

    /** «Сообщения»: список личных переписок; открывается из «Друзей». */
    @Serializable
    data object Messages : Route

    /** Личная переписка по id треда; в шапке — имя собеседника. */
    @Serializable
    data class Thread(val id: String) : Route

    /** «Сообщество»: кто играет, чаты, «Слушатели», чарты, плейлисты; вход — карточка на Главной. */
    @Serializable
    data object Community : Route

    /** «Комнаты» — совместное прослушивание (К3, `Route.rooms` iPhone): список, приглашения, очередь; вход — «Приватность» и тост «Войти». */
    @Serializable
    data object Rooms : Route

    /** Групповой чат («public» · «deep», `GroupId.raw`; неизвестный id — «Общий», `GroupId.safe`); в шапке — его название. */
    @Serializable
    data class Group(val raw: String) : Route

    /** Итоги месяца или года на весь экран: своя шапка внутри экрана, панели внизу нет ([isFullScreen]). */
    @Serializable
    data class Recap(@Serializable(with = RecapRefSerializer::class) val ref: RecapRef) : Route

    companion object {
        /** Корень вкладки. */
        fun root(tab: Tab): Route = when (tab) {
            Tab.search -> Search
            Tab.profile -> Settings
            Tab.library -> Library
            Tab.home -> Home
        }
    }
}

/** Экран на весь экран: без шапки навигации и нижней панели (итоги рисуют свою шапку и закрываются сами). */
val Route.isFullScreen: Boolean get() = this is Route.Recap

/** Поиск и фильтр этих списков должны оставаться рядом с системной кнопкой назад при любой прокрутке. */
internal val Route.pinsPlaylistControls: Boolean get() = this == Route.Liked || this is Route.Playlist

internal val LocalPinnedPlaylistControls = staticCompositionLocalOf { false }

/** Запись стека; `id` растёт с каждым push и никогда не повторяется внутри вкладки (ключ сохранённого состояния). */
@Serializable
data class NavEntry(val id: Int, val route: Route)

/** Стеки всех вкладок. Неизменяемые: каждое действие возвращает новый набор. Корень вкладки всегда на месте. */
@Serializable
data class NavStacks(
    private val stacks: Map<String, List<NavEntry>> = emptyMap(),
    private val nextId: Int = FIRST_PUSHED_ID,
) {
    /** Стек вкладки снизу вверх; пока ничего не открывали — один корень. */
    fun stack(tab: Tab): List<NavEntry> = stacks[tab.name] ?: listOf(rootEntry(tab))

    fun top(tab: Tab): NavEntry = stack(tab).last()

    /** Сколько экранов поверх корня. */
    fun depth(tab: Tab): Int = stack(tab).size - 1

    fun isNested(tab: Tab): Boolean = depth(tab) > 0

    /** Тот же экран подряд (двойной тап по карточке) второй раз не открываем. */
    fun push(tab: Tab, route: Route): NavStacks {
        if (top(tab).route == route) return this
        val entry = NavEntry(nextId, route)
        return NavStacks(stacks + (tab.name to stack(tab) + entry), nextId + 1)
    }

    /** Закрыть верхний экран; корень не закрывается. */
    fun pop(tab: Tab): NavStacks {
        val current = stack(tab)
        if (current.size <= 1) return this
        return NavStacks(stacks + (tab.name to current.dropLast(1)), nextId)
    }

    fun popToRoot(tab: Tab): NavStacks {
        if (!isNested(tab)) return this
        return NavStacks(stacks + (tab.name to listOf(rootEntry(tab))), nextId)
    }

    /** Удалить комнату из истории каждой вкладки. У сохранённых диалогов остаются те же id и черновики. */
    fun finishRoom(threadExists: (String) -> Boolean): NavStacks {
        var result = this
        for (tab in Tab.entries) {
            val original = stack(tab)
            if (original.none { it.route == Route.Rooms }) continue
            val kept = original.filterNot { it.route == Route.Rooms }.toMutableList()
            if (original.last().route == Route.Rooms) {
                val previous = kept.last().route
                if (previous is Route.Thread && !threadExists(previous.id)) kept.removeAt(kept.lastIndex)
                val target = kept.last().route
                if (target !is Route.Group && target !is Route.Thread && target != Route.Community) {
                    kept.add(NavEntry(result.nextId, Route.Community))
                    result = result.copy(nextId = result.nextId + 1)
                }
            }
            result = result.copy(stacks = result.stacks + (tab.name to kept))
        }
        return result
    }

    /** Все живые записи — чтобы убрать то, что держат закрытые экраны (кэш страниц). */
    fun liveIds(): Set<Int> = Tab.entries.flatMapTo(HashSet()) { tab -> stack(tab).map { it.id } }

    /** Ключи экранов в стеках (для `SaveableStateHolder`): снятые со стека теряют сохранённое состояние. */
    fun liveKeys(): Set<String> = Tab.entries.flatMapTo(HashSet()) { tab -> stack(tab).map { pageKey(tab, it.id) } }

    fun encode(): String = Json.encodeToString(this)

    companion object {
        private const val FIRST_PUSHED_ID = 1
        private const val ROOT_ID = 0

        fun rootEntry(tab: Tab): NavEntry = NavEntry(ROOT_ID, Route.root(tab))

        /** Битая или чужая сохранёнка — чистые стеки, а не падение при запуске. */
        fun decode(text: String): NavStacks = runCatching { Json.decodeFromString<NavStacks>(text) }.getOrDefault(NavStacks())
    }
}

/** Состояние навигации для Compose; логика — в [NavStacks]. */
@Stable
class NavController(initial: NavStacks = NavStacks()) {
    var stacks by mutableStateOf(initial)
        private set

    fun push(tab: Tab, route: Route) {
        Actions.note(Action.OPEN, route.action())
        stacks = stacks.push(tab, route)
    }

    /** `true`, если был что закрывать (иначе «назад» — дело системы: закрыть приложение). */
    fun pop(tab: Tab): Boolean {
        if (!stacks.isNested(tab)) return false
        stacks = stacks.pop(tab)
        return true
    }

    fun finishRoom(threadExists: (String) -> Boolean) {
        stacks = stacks.finishRoom(threadExists)
    }

    /** Предпросмотр мог закончиться после перехода по ссылке. Новый экран жестом со старого не закрываем. */
    internal fun popIfCurrent(tab: Tab, expectedId: Int): Boolean =
        stacks.top(tab).id == expectedId && pop(tab)

    fun popToRoot(tab: Tab): Boolean {
        if (!stacks.isNested(tab)) return false
        stacks = stacks.popToRoot(tab)
        return true
    }

    companion object {
        val Saver: Saver<NavController, String> = Saver(
            save = { it.stacks.encode() },
            restore = { NavController(NavStacks.decode(it)) },
        )
    }
}

private const val PUSH_MS = 280
private const val TAB_FADE_MS = 160
private const val PARALLAX_DIVIDER = 4
private val HeaderHeight = 56.dp
private val HeaderTop = Sp.s2

/** Высота шапки вложенного экрана (без строки состояния): круг ‹ и заголовок. */
val NavHeaderHeight: Dp = HeaderHeight

internal fun pageKey(tab: Tab, entryId: Int): String = "${tab.name}:$entryId"

private data class Page(val tab: Tab, val entry: NavEntry) {
    val key: String get() = pageKey(tab, entry.id)
}

/**
 * Показывает верхний экран стека [tab]. Новый экран выезжает справа, закрытый уходит вправо, смена вкладки — без
 * перемещения страниц, лишь короткое проявление входящей. Состояние закрытых из виду экранов (прокрутка) хранит `SaveableStateHolder`; остальное — хозяин экранов.
 *
 * @param content экран; получает отступ сверху (строка состояния и шапка, если экран вложенный).
 */
@Composable
fun NavHost(
    tab: Tab,
    stacks: NavStacks,
    onBack: () -> Unit,
    backEnabled: Boolean,
    onPop: (Int) -> Boolean,
    modifier: Modifier = Modifier,
    content: @Composable (entry: NavEntry, topPadding: Dp) -> Unit,
) {
    val holder = rememberSaveableStateHolder()
    val knownKeys = remember { HashSet<String>() }
    LaunchedEffect(stacks) {
        val live = stacks.liveKeys()
        knownKeys.filter { it !in live }.forEach(holder::removeState)
        knownKeys.clear()
        knownKeys.addAll(live)
    }
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val top = Page(tab, stacks.top(tab))
    val seek = remember { SeekableTransitionState(top) }
    val motionAllowed = rememberPlayerMotionAllowed()
    val pages = rememberTransition(seek, label = "nav")
    val currentTop by rememberUpdatedState(top)
    val scope = rememberCoroutineScope()
    LaunchedEffect(top) { seek.animateTo(top) }
    PredictiveBackHandler(enabled = backEnabled && stacks.isNested(tab)) { events ->
        val leaving = top
        val previous = Page(tab, stacks.pop(tab).top(tab))
        try {
            events.collect { event ->
                if (leaving == currentTop) seek.seekTo(event.progress.coerceIn(0f, 1f), previous)
            }
            if (leaving != currentTop || !onPop(leaving.entry.id)) seek.animateTo(currentTop)
        } catch (cancelled: CancellationException) {
            // Обратная анимация переживает отмену корутины системного жеста.
            scope.launch { seek.animateTo(currentTop) }
            throw cancelled
        }
    }
    pages.AnimatedContent(
        modifier = modifier.fillMaxSize(),
        transitionSpec = { if (motionAllowed) pageTransition(initialState, targetState) else EnterTransition.None togetherWith ExitTransition.None },
        contentKey = { it.key },
    ) { page ->
        holder.SaveableStateProvider(page.key) {
            val nested = page.entry.id != NavStacks.rootEntry(page.tab).id
            // У вкладки только прозрачность: её реальные кнопки доступны сразу.
            // Во время движущегося push/pop (в том числе predictive back) блокируем касания.
            val animating = transition.isRunning && pages.segment.initialState.tab == pages.segment.targetState.tab
            val slot = remember { HeaderSlot() }
            CompositionLocalProvider(LocalHeaderSlot provides slot) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Theme.background)
                    .then(if (page != top) Modifier.clearAndSetSemantics { } else Modifier)
                    .then(if (animating || page != top) Modifier.swallowTouches() else Modifier),
            ) {
                com.folzy.sonar.ui.theme.MobilePageBackdrop()
                val header = nested && !page.entry.route.isFullScreen
                val glow = listGlowFor(page.entry.route)
                if (glow != null) ListGlow(glow, Modifier.align(Alignment.TopStart), scroll = { slot.scroll })
                val contentTop = if (header) statusBar + HeaderHeight + HeaderTop else statusBar
                if (header && page.entry.route.pinsPlaylistControls) {
                    // Поле поиска и сам список начинаются ниже закрепленной строки; при прокрутке
                    // отступ не может уйти вместе с первым треком под часы или кнопки.
                    CompositionLocalProvider(LocalPinnedPlaylistControls provides true) {
                        Box(Modifier.fillMaxSize().padding(top = contentTop)) { content(page.entry, 0.dp) }
                    }
                } else {
                    content(page.entry, contentTop)
                }
                if (header) {
                    NavHeader(
                        settingsHeader = page.tab == Tab.profile && page.entry.route.hasSettingsHeader,
                        title = headerTitle(page.entry.route),
                        capsule = capsuleTitle(page.entry.route),
                        glow = glow,
                        slot = slot,
                        onBack = onBack,
                        statusBar = statusBar,
                    )
                }
            }
            }
        }
    }
}

/** При перемещении страниц или на уходящем экране касания не доходят до содержимого. */
private fun Modifier.swallowTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

private val Route.hasSettingsHeader get() = when (this) {
    is Route.SettingsPage, Route.Services, Route.Stats, Route.Privacy, Route.Taste, Route.Subscription,
    Route.Storage, Route.Updates, Route.Update, Route.AppIcon -> true
    else -> false
}

/** Заголовок в шапке вложенного экрана; у страниц исполнителя и альбома своё крупное имя — шапка только с ‹. */
@Composable
private fun headerTitle(route: Route): String? = when (route) {
    is Route.SettingsPage -> t(route.pane.title)
    Route.Services -> t("Сервисы")
    Route.Stats -> t("Статистика")
    Route.Taste -> t("Вкус")
    Route.Privacy -> t("Приватность")
    Route.AppIcon -> t("Значок приложения")
    Route.Subscription -> t("Подписка")
    Route.Friends -> t("Друзья")
    Route.Messages -> t("Сообщения")
    Route.Community -> t("Сообщество")
    Route.Rooms -> t("Комнаты")
    is Route.Thread -> threadTitle(route.id)
    is Route.Group -> t(GroupId.safe(route.raw).title)
    Route.Storage -> t("Хранилище")
    Route.Updates -> t("Обновления")
    Route.Update -> t("Обновление")
    else -> null
}

/** Имя собеседника; пока список тредов не загружен — шапка только с ‹. */
@Composable
private fun threadTitle(id: String): String? {
    val state by SonarApp.dm.state.collectAsState()
    return state.threads.firstOrNull { it.id == id }?.let { SocialLogic.threadName(it, state.names) }
}

@Composable
private fun NavHeader(settingsHeader: Boolean, title: String?, capsule: String?, glow: ListGlowSpec?, slot: HeaderSlot, onBack: () -> Unit, statusBar: Dp) {
    // шапка закрашена фоном, чтобы строки под ней не просвечивали; у страниц с цветом сверху поверх фона — тот же цвет,
    // он стоит наверху страницы, швов под строкой состояния нет (как `ListGlowStrip` на iPhone)
    Box(Modifier.fillMaxWidth().then(if (settingsHeader) Modifier else Modifier.background(Theme.background))) {
        if (glow != null) {
            Box(Modifier.matchParentSize().clipToBounds()) { ListGlow(glow, Modifier.wrapContentHeight(align = Alignment.Top, unbounded = true), scroll = { slot.scroll }) }
        }
        NavHeaderRow(title, if (settingsHeader) title else capsule, slot, onBack, statusBar, settingsHeader)
    }
}

@Composable
private fun NavHeaderRow(title: String?, capsule: String?, slot: HeaderSlot, onBack: () -> Unit, statusBar: Dp, settingsHeader: Boolean) {
    if (settingsHeader && capsule != null && slot.content == null) {
        Box(Modifier.fillMaxWidth().padding(top = statusBar + HeaderTop).height(HeaderHeight - HeaderTop).padding(horizontal = Sp.gutter)) {
            Box(Modifier.matchParentSize().padding(start = 48.dp + Sp.s3),
                contentAlignment = Alignment.Center) {
                Box(Modifier.fillMaxWidth().height(Ctl.m).playerSurface(PlayerSurfaceRole.Mini, CircleShape))
            }
            Text(capsule, style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 48.dp + Sp.s3))
            Box(Modifier.align(Alignment.CenterStart)) {
                CircleButton(R.drawable.ic_back, t("навигация::Назад"), onBack, size = 48.dp, iconSize = 20.dp, chromeMaterial = true)
            }
        }
        return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = statusBar + HeaderTop)
            .height(HeaderHeight - HeaderTop)
            .padding(horizontal = Sp.gutter),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircleButton(R.drawable.ic_back, t("навигация::Назад"), onBack, size = if (settingsHeader) 48.dp else Ctl.m, iconSize = 20.dp, chromeMaterial = settingsHeader)
        if (capsule != null) {
            // название страницы в капсуле, как у `HeaderTitleCapsule` iPhone
            Box(
                Modifier
                    .padding(start = Sp.s3)
                    .weight(1f)
                    .height(Ctl.m)
                    .then(if (settingsHeader) Modifier.playerSurface(PlayerSurfaceRole.Mini, CircleShape) else Modifier.background(Theme.raised, CircleShape))
                    .padding(horizontal = Sp.s4),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = capsule,
                    style = TypeScale.sub.style(FontWeight.SemiBold),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (title != null) {
            Text(
                text = title,
                style = TypeScale.sub.style(FontWeight.SemiBold),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = Sp.s3),
            )
        }
        // кнопки справа, которые экран положил через `HeaderActions` (меню списка, поиск)
        val actions = slot.content
        if (actions != null) {
            if (capsule == null) Spacer(Modifier.weight(1f))
            Row(Modifier.padding(start = Sp.s3), horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) { actions() }
        }
    }
}

/** Вглубь — справа налево, назад — наоборот; вкладки проявляются без перемещения старого экрана. */
private fun pageTransition(from: Page, to: Page): ContentTransform {
    val transform = when {
        from.tab != to.tab ->
            fadeIn(tween(TAB_FADE_MS), initialAlpha = 0.88f) togetherWith ExitTransition.None
        to.entry.id > from.entry.id ->
            (slideInHorizontally(tween(PUSH_MS)) { it } togetherWith
                (slideOutHorizontally(tween(PUSH_MS)) { -it / PARALLAX_DIVIDER } + fadeOut(tween(PUSH_MS))))
                .apply { targetContentZIndex = 1f }
        else ->
            (slideInHorizontally(tween(PUSH_MS)) { -it / PARALLAX_DIVIDER } + fadeIn(tween(PUSH_MS)) togetherWith
                slideOutHorizontally(tween(PUSH_MS)) { it })
                .apply { targetContentZIndex = -1f }
    }
    return transform
}

internal fun Route.action(): Action = when (this) {
    Route.Home -> Action.HOME
    Route.Search -> Action.SEARCH
    Route.Library -> Action.LIBRARY
    Route.Settings, is Route.SettingsPage -> Action.SETTINGS
    Route.Services -> Action.SERVICES
    Route.Stats -> Action.STATS
    Route.Storage -> Action.STORAGE
    Route.Updates, Route.Update -> Action.UPDATES
    Route.Taste -> Action.TASTE
    Route.Privacy -> Action.PRIVACY
    Route.AppIcon -> Action.ICON
    Route.Subscription -> Action.SUBSCRIPTION
    is Route.Album -> Action.ALBUM
    is Route.Artist -> Action.ARTIST
    is Route.Playlist, is Route.SmartPlaylist, is Route.ServicePlaylist -> Action.PLAYLIST
    Route.Friends, Route.Messages, Route.Rooms, Route.Community -> Action.SOCIAL
    else -> Action.OTHER
}
