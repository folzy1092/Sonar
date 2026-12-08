package com.folzy.sonar.core.offline

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Фильтры, очередь, плашка и поиск офлайна — порт `ios/SonarTests/OfflineTests.swift` на тех же данных. */
class OfflineFilterTest {
    private fun track(ref: String, title: String = "t", artist: String = "a", album: String? = null) =
        Track(ref = ref, title = title, artist = artist, album = album?.let { AlbumRef("yml:1", it) }, durationMs = 1)

    @Test
    fun filterKeepsOnlyAvailable() {
        val filter = OfflineFilter { it != "ym:2" }
        val list = listOf(track("ym:1"), track("ym:2"), track("ym:3"))
        assertEquals(listOf("ym:1", "ym:3"), filter.tracks(list).map { it.ref })
        assertEquals(2, filter.count(list))
    }

    @Test
    fun allFilterHidesNothing() {
        val list = listOf(track("ym:1"), track("ym:2"))
        assertEquals(2, OfflineFilter.all.count(list))
    }

    @Test
    fun countTextShowsBothNumbersWhenPartial() {
        val partial = OfflineFilter.countText(available = 12, total = 40)
        assertTrue("12" in partial && "40" in partial, partial)
        assertFalse(OfflineFilter.countText(available = 3, total = 3).contains("офлайн"))
    }

    @Test
    fun pruneKeepsCurrentInPlace() {
        // доступны чётные; текущий (5) недоступен, но остаётся
        val result = OfflineQueue.prune(listOf(0, 1, 2, 5, 3, 4), pos = 3) { it % 2 == 0 }
        assertEquals(listOf(0, 2, 5, 4), result.order)
        assertEquals(2, result.pos)
    }

    @Test
    fun pruneWithBrokenPositionDropsAllUnavailable() {
        val result = OfflineQueue.prune(listOf(1, 2, 3), pos = 7) { it != 2 }
        assertEquals(listOf(1, 3), result.order)
        assertEquals(0, result.pos)
    }

    @Test
    fun suggestOncePerOutage() {
        var state = OfflineSuggest.next(shown = false, online = false, modeOn = false, enabled = true)
        assertTrue(state.show)
        state = OfflineSuggest.next(state.shown, online = false, modeOn = false, enabled = true)
        assertFalse(state.show, "та же пропажа — без новой плашки")
        state = OfflineSuggest.next(state.shown, online = true, modeOn = false, enabled = true)
        assertFalse(state.shown, "сеть вернулась — счёт сначала")
        assertTrue(OfflineSuggest.next(state.shown, online = false, modeOn = false, enabled = true).show)
    }

    @Test
    fun suggestSilentWhenModeOnOrDisabled() {
        assertFalse(OfflineSuggest.next(shown = false, online = false, modeOn = true, enabled = true).show)
        assertFalse(OfflineSuggest.next(shown = false, online = false, modeOn = false, enabled = false).show)
    }

    @Test
    fun searchMatchesEveryWordAcrossFields() {
        val list = listOf(
            track("ym:1", title = "Blinding Lights", artist = "The Weeknd", album = "After Hours"),
            track("ym:2", title = "Lights Up", artist = "Harry Styles"),
        )
        assertEquals(listOf("ym:1"), OfflineSearch.match(list, "lights weeknd").map { it.ref })
        assertEquals(listOf("ym:1"), OfflineSearch.match(list, "after").map { it.ref })
        assertEquals(listOf("ym:1", "ym:2"), OfflineSearch.match(list, "LIGHTS").map { it.ref })
        assertEquals(emptyList(), OfflineSearch.match(list, "  "))
    }
}
