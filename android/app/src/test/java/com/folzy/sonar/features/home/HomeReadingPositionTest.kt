package com.folzy.sonar.features.home

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class HomeReadingPositionTest {
    private val keys = listOf("header", "liked", "server", "recent")
    private val initial = listOf(HomeFrame("liked", -36, 100), HomeFrame("server", 64, 0), HomeFrame("recent", 64, 200))
    private fun reader() = HomeReadingPosition().also { assertNull(it.update(keys, initial, false, false)) }

    @Test fun moveOrUpdatePreservesReadPartOfVisibleSection() {
        val moved = listOf("header", "recent", "liked", "server")
        assertEquals(HomePoint(2, 36), reader().update(moved, listOf(HomeFrame("recent", 0, 200)), false, false))
        assertEquals(HomePoint(1, 36), reader().update(keys, listOf(HomeFrame("liked", -1, 120)), false, false))
        assertEquals(HomePoint(1, 19), reader().update(keys, listOf(HomeFrame("liked", -1, 20)), false, false))
        assertNull(reader().update(moved, listOf(HomeFrame("liked", -36, 100)), false, false))
    }

    @Test fun removalOrEmptyResultMovesToFirstRemainingNeighbour() {
        assertEquals(HomePoint(2, 0), reader().update(keys - "liked", initial.drop(1), false, false))
        assertEquals(HomePoint(3, 0), reader().update(keys, listOf(HomeFrame("liked", 0, 0)) + initial.drop(1), false, false))
        assertEquals(HomePoint(0, 0), reader().update(listOf("header"), emptyList(), false, false))
        assertNull(reader().update(emptyList(), emptyList(), false, true))
    }

    @Test fun neverSnapBackDuringUserScrollOrNavigationToTop() {
        val r = reader()
        assertNull(r.update(keys, initial.drop(1), true, false))
        assertNull(r.update(keys, initial, false, true))
        assertNull(r.update(keys - "liked", initial.drop(1), false, false))
        assertNull(reader().update(keys, listOf(HomeFrame("liked", -55, 100)), false, false))
    }
}
