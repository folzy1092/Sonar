package com.folzy.sonar.app.nav

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier

/**
 * Что корень отдаёт каждому экрану вкладки: отступы под строкой состояния, шапкой и нижней панелью, `nestedScroll`
 * для сворачивания панели и «к началу» по тапу на активную вкладку.
 *
 * @param active экран сверху стека (экран под ним или уходящий на «к началу» не реагирует).
 */
@Immutable
class PageEnv(
    val padding: PaddingValues,
    val modifier: Modifier,
    val active: Boolean,
    val toTopRequests: Int,
    val onAtTop: () -> Unit,
)

/**
 * Связывает список с панелью: вернулся к началу (в том числе программно, мимо `nestedScroll`) — счёт прокрутки с нуля;
 * новая просьба «к началу» — прокрутить. Старые просьбы при возвращении на экран не повторяются.
 */
@Composable
fun PageScrollEffects(listState: LazyListState, env: PageEnv) {
    var handled by rememberSaveable { mutableIntStateOf(env.toTopRequests) }
    LaunchedEffect(listState, env.active) {
        if (!env.active) return@LaunchedEffect
        snapshotFlow { listState.canScrollBackward }.collect { if (!it) env.onAtTop() }
    }
    LaunchedEffect(env.toTopRequests, env.active) {
        if (!env.active || env.toTopRequests <= handled) return@LaunchedEffect
        handled = env.toTopRequests
        listState.animateScrollToItem(0)
    }
}
