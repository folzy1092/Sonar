package com.folzy.sonar.app.root

import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Корневой экран: контент выбранной вкладки + нижняя панель (BottomChrome). Порт RootView iPhone (низ экрана,
// IOS_COMPACT Э4). «Назад» на корне вкладки — системное (закрыть приложение): BackHandler нужен только когда есть что
// закрывать (вложенный экран, плеер), в A0 таких нет.

/** Сколько затемнение под панелью заходит выше неё (BottomFade на iPhone). */
private const val FADE_REACH = 28f
private const val FADE_ALPHA = 0.92f

/** Запас под последней строкой списка сверх панели — как `rootListInset` iPhone (`+ 30`): строка не прячется под затемнением. */
private const val LIST_BOTTOM_RESERVE = 30f
private const val PLACEHOLDER_ROWS = 40
private val PlaceholderRowHeight = 56.dp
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

/** @param mini что играет; `null` — ничего (A0: плеера ещё нет, поэтому панель не сворачивается — как на iPhone). */
@Composable
fun RootScreen(mini: MiniPlayerState? = null, modifier: Modifier = Modifier) {
    val chrome = rememberSaveable(saver = ChromeController.Saver) { ChromeController() }
    val state = chrome.state
    val hasMini = mini != null
    val collapsed = state.isCollapsed(hasMini)
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val chromeHeight by animateFloatAsState(
        ChromeLayout.visibleHeight(hasMini, collapsed, state.nested), ChromeHeightSpec, label = "chrome-height",
    )
    val chromeOffset = chromeHeight.dp + ChromeLayout.EDGE_PADDING.dp + navBottom

    Box(modifier.fillMaxSize().background(Theme.background)) {
        // позиция прокрутки вкладки не хранится: при переключении список начинается сверху (iPhone держит все четыре живыми)
        TabRoot(
            tab = state.tab,
            bottomPadding = chromeOffset + LIST_BOTTOM_RESERVE.dp,
            toTopRequests = chrome.toTopRequests,
            onScrolled = chrome::scrolled,
        )

        // под панелью — затемнение к низу: строки списка не торчат между мини-плеером и краем
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(chromeOffset + FADE_REACH.dp)
                .background(Brush.verticalGradient(listOf(Theme.background.copy(alpha = 0f), Theme.background.copy(alpha = FADE_ALPHA)))),
        )

        // полоса фона под часами: строки списка не просвечивают сквозь строку состояния (`statusBarBackdrop` iPhone —
        // плоский `Theme.background`, без градиента)
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(WindowInsets.statusBars.asPaddingValues().calculateTopPadding())
                .background(Theme.background),
        )

        BottomChrome(
            selected = state.tab,
            collapsed = collapsed,
            mini = mini,
            onTab = { chrome.tapped(it, hasMini) },
            // плеера в A0 нет — колбэки подключит этап плеера
            onMiniOpen = {},
            onMiniToggleLike = {},
            onMiniTogglePlay = {},
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = navBottom + ChromeLayout.EDGE_PADDING.dp),
        )
    }
}

/** Смещение прокрутки из дельт, которые потратил список (в dp); новая вкладка — новый счёт с нуля. */
private class ScrollOffsetConnection(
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

/** Корень вкладки — заглушка до A3: заголовок и длинный список, чтобы проверять сворачивание панели. */
@Composable
private fun TabRoot(tab: Tab, bottomPadding: Dp, toTopRequests: Int, onScrolled: (Float) -> Unit) {
    // key(tab): у каждой вкладки свой список и своя позиция прокрутки
    key(tab) {
        val density = LocalDensity.current.density
        val connection = remember(tab, density) { ScrollOffsetConnection(density, onScrolled) }
        val listState = rememberLazyListState()
        LaunchedEffect(listState, connection) {
            snapshotFlow { listState.canScrollBackward }.collect { if (!it) connection.reset() }
        }
        LaunchedEffect(toTopRequests) {
            if (toTopRequests > 0) listState.animateScrollToItem(0)
        }
        val title = tab.title
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().nestedScroll(connection),
            contentPadding = PaddingValues(
                top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding(),
                bottom = bottomPadding,
            ),
        ) {
            item {
                Text(
                    text = title,
                    style = TypeScale.display.style(),
                    color = Theme.text,
                    modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s4),
                )
            }
            // TODO A3: настоящие экраны вкладок вместо рыбы; «Строка N» — временный текст, не через t()
            items((1..PLACEHOLDER_ROWS).toList()) { n ->
                Text(
                    text = "Строка $n",
                    style = TypeScale.body.style(),
                    color = Theme.text,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(PlaceholderRowHeight)
                        .padding(horizontal = Sp.gutter)
                        .wrapContentHeight(Alignment.CenterVertically),
                )
            }
        }
    }
}

@Preview(widthDp = 360, heightDp = 720, showBackground = true, backgroundColor = 0xFF0E0E0E)
@Composable
private fun RootScreenPreview() {
    SonarTheme {
        RootScreen(
            mini = MiniPlayerState(title = "Demo track", artist = "Demo artist", isPlaying = true, isLiked = false, progress = 0.4f),
        )
    }
}
