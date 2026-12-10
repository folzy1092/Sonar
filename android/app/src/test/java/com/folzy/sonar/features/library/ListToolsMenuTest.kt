package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class ListToolsMenuTest {
    private fun track(n: Int) = Track(ref = "ym:$n", title = "Песня$n", artist = "Артист")

    private fun labels(tracks: List<Track>, dupes: DupesSource? = DupesSource.Liked) =
        listToolsItems(ListToolsState(), tracks, dupes).map { it.label }

    @Test
    fun convertIsFirstItemForNonEmptyList() {
        assertEquals(listOf("Конвертировать", "Экспорт"), labels(listOf(track(1)), dupes = null))
        assertEquals(listOf("Конвертировать", "Найти дубли", "Экспорт"), labels(listOf(track(1), track(2))))
    }

    @Test
    fun emptyListHasNoItems() {
        assertEquals(emptyList(), labels(emptyList()))
    }

    @Test
    fun convertItemOpensSheetForWholeList() {
        val state = ListToolsState()
        val item = listToolsItems(state, listOf(track(1), track(2)), dupes = null).first { it.label == "Конвертировать" }
        assertFalse(state.converting)
        item.onClick()
        assertTrue(state.converting)
    }
}
