package com.folzy.sonar.app.root

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

// Правила панели — как в ios/Sonar/App/ChromeState.swift (менять в обоих местах).
class ChromeStateTest {
    private fun scrolledThrough(vararg offsets: Float): ChromeState =
        offsets.fold(ChromeState()) { state, offset -> state.scrolled(offset) }

    @Test
    fun onlyVisibleChangesInvalidateChromeDuringLongScroll() {
        var state = ChromeState()
        var logicalUpdates = 0
        var visibleUpdates = 0
        val offsets = (1..1000).toList() + (999 downTo 0).toList()
        for (offset in offsets) {
            val next = state.scrolled(offset.toFloat())
            if (next != state) logicalUpdates++
            if (next.presentation() != state.presentation()) visibleUpdates++
            state = next
        }
        assertEquals(1952, logicalUpdates)
        assertEquals(2, visibleUpdates)
        assertFalse(state.collapsed)
        assertEquals(0f, state.anchor)
    }

    @Test
    fun tabsGoInSpecOrderWithRussianTitles() {
        assertEquals(listOf(Tab.home, Tab.library, Tab.search, Tab.profile), Tab.entries)
        assertEquals(listOf("Главная", "Медиатека", "Поиск", "Профиль"), Tab.entries.map { it.title })
    }

    @Test
    fun startsOnHomeExpanded() {
        val state = ChromeState()
        assertEquals(Tab.home, state.tab)
        assertFalse(state.collapsed)
    }

    @Test
    fun selectSwitchesTab() {
        assertEquals(Tab.search, ChromeState().select(Tab.search).tab)
    }

    @Test
    fun selectExpandsCollapsedBar() {
        val state = scrolledThrough(10f, 50f).select(Tab.library)
        assertFalse(state.collapsed)
        assertEquals(Tab.library, state.tab)
    }

    @Test
    fun scrollingDownPastThresholdCollapses() {
        assertTrue(scrolledThrough(10f, 40f).collapsed)
    }

    @Test
    fun scrollingExactlyThresholdDoesNotCollapse() {
        assertFalse(scrolledThrough(ChromeState.THRESHOLD).collapsed)
    }

    @Test
    fun smallJitterDoesNotToggle() {
        assertFalse(scrolledThrough(5f, 20f, 15f, 22f, 12f, 23f).collapsed)
    }

    @Test
    fun scrollingUpPastThresholdExpands() {
        val collapsed = scrolledThrough(10f, 100f)
        assertTrue(collapsed.collapsed)
        assertFalse(collapsed.scrolled(100f - ChromeState.THRESHOLD - 1f).collapsed)
    }

    @Test
    fun smallScrollUpKeepsCollapsed() {
        assertTrue(scrolledThrough(10f, 100f, 90f).collapsed)
    }

    @Test
    fun anchorFollowsFingerSoLongScrollUpNeedsOnlyThresholdFromTurn() {
        // вниз до 200, потом вверх до 150 (больше порога от разворота, но меньше от начала) — уже развёрнуто
        assertFalse(scrolledThrough(10f, 200f, 175f, 150f).collapsed)
    }

    @Test
    fun topEdgeExpandsAndResetsAnchor() {
        val state = scrolledThrough(10f, 100f).scrolled(0f)
        assertFalse(state.collapsed)
    }

    @Test
    fun expandWithoutTabChange() {
        val collapsed = scrolledThrough(10f, 100f).select(Tab.library).scrolled(5f).scrolled(80f)
        assertTrue(collapsed.collapsed)
        val expanded = collapsed.expand()
        assertFalse(expanded.collapsed)
        assertEquals(Tab.library, expanded.tab)
    }

    @Test
    fun expandThenScrollReanchorsInsteadOfCollapsingAtOnce() {
        val state = scrolledThrough(10f, 100f).expand().scrolled(300f)
        assertFalse(state.collapsed)
        assertTrue(state.scrolled(300f + ChromeState.THRESHOLD + 1f).collapsed)
    }

    @Test
    fun tapOnCollapsedCurrentTabOnlyExpands() {
        assertEquals(TabTap.expand, TabTap.of(Tab.home, current = Tab.home, collapsed = true))
    }

    @Test
    fun tapOnExpandedCurrentTabGoesToTop() {
        assertEquals(TabTap.toTop, TabTap.of(Tab.home, current = Tab.home, collapsed = false))
    }

    @Test
    fun tapOnOtherTabSelectsEvenWhenCollapsed() {
        assertEquals(TabTap.select, TabTap.of(Tab.search, current = Tab.home, collapsed = true))
        assertEquals(TabTap.select, TabTap.of(Tab.search, current = Tab.home, collapsed = false))
    }

    @Test
    fun tapOnOtherTabSwitchesAndExpandsWithoutScrollToTop() {
        val result = scrolledThrough(10f, 100f).tapped(Tab.library, hasMini = true)
        assertEquals(Tab.library, result.state.tab)
        assertFalse(result.state.collapsed)
        assertFalse(result.toTop)
    }

    @Test
    fun tapOnCurrentTabOfCollapsedBarWithMiniOnlyExpands() {
        val collapsed = scrolledThrough(10f, 100f)
        val result = collapsed.tapped(Tab.home, hasMini = true)
        assertFalse(result.state.collapsed)
        assertEquals(Tab.home, result.state.tab)
        assertFalse(result.toTop)
    }

    @Test
    fun tapOnCurrentTabWithoutMiniGoesToTopEvenIfScrollAskedToCollapse() {
        // без мини-плеера панель не сворачивается — тап по текущей вкладке значит «к началу»
        val asked = scrolledThrough(10f, 100f)
        assertTrue(asked.collapsed)
        assertFalse(asked.isCollapsed(hasMini = false))
        val result = asked.tapped(Tab.home, hasMini = false)
        assertTrue(result.toTop)
        assertEquals(asked, result.state)
    }

    @Test
    fun tapOnCurrentTabOfExpandedBarGoesToTop() {
        val result = ChromeState().tapped(Tab.home, hasMini = true)
        assertTrue(result.toTop)
        assertEquals(ChromeState(), result.state)
    }

    @Test
    fun visibleCollapseNeedsMiniAndRootScreen() {
        val asked = scrolledThrough(10f, 100f)
        assertTrue(asked.isCollapsed(hasMini = true))
        assertFalse(asked.isCollapsed(hasMini = false))
        assertFalse(asked.withNested(true).isCollapsed(hasMini = true))
    }

    @Test
    fun nestedScreenIgnoresScrolling() {
        val state = ChromeState().withNested(true)
        assertEquals(state, state.scrolled(10f).scrolled(500f))
    }

    @Test
    fun leavingNestedScreenReanchors() {
        val back = ChromeState().withNested(true).withNested(false)
        assertFalse(back.scrolled(400f).collapsed)
    }

    @Test
    fun collapsedFormNeedsMiniPlayerAndRootScreen() {
        assertTrue(ChromeLayout.isCollapsed(requested = true, hasMini = true, nested = false))
        assertFalse(ChromeLayout.isCollapsed(requested = true, hasMini = false, nested = false))
        assertFalse(ChromeLayout.isCollapsed(requested = true, hasMini = true, nested = true))
        assertFalse(ChromeLayout.isCollapsed(requested = false, hasMini = true, nested = false))
    }

    @Test
    fun visibleHeightMatchesVisibleTabsAndMiniPlayer() {
        assertEquals(52f, ChromeLayout.visibleHeight(hasMini = false, collapsed = false))
        assertEquals(114f, ChromeLayout.visibleHeight(hasMini = true, collapsed = false))
        assertEquals(52f, ChromeLayout.visibleHeight(hasMini = true, collapsed = true))
        assertEquals(114f, ChromeLayout.visibleHeight(hasMini = true, collapsed = false, nested = true))
        assertEquals(114f, ChromeLayout.visibleHeight(hasMini = true, collapsed = true, nested = true))
        assertEquals(0f, ChromeLayout.visibleHeight(hasMini = false, collapsed = false, nested = true))
        assertEquals(114f, ChromeLayout.TOTAL_HEIGHT)
    }

    @Test
    fun scrollOffsetGrowsWhenContentMovesUpAndNeverGoesNegative() {
        // список потратил −30 (палец вверх, контент вниз по экрану → смещение растёт); +50 — назад выше верха
        assertEquals(30f, ScrollOffset.advance(0f, -30f))
        assertEquals(0f, ScrollOffset.advance(30f, 50f))
    }
}
