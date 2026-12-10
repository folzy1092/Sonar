package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Test

class ListToolsMenuTest {
    private fun track(n: Int) = Track(ref = "ym:$n", title = "Песня$n", artist = "Артист")

    private fun labels(tracks: List<Track>, dupes: DupesSource? = DupesSource.Liked) =
        listToolsItems(ListToolsState(), "Список", tracks, dupes).map { it.label }

    @Test
    fun convertIsFirstItemForNonEmptyList() {
        assertEquals(listOf("Конвертировать", "Экспорт"), labels(listOf(track(1)), dupes = null))
        assertEquals(listOf("Конвертировать", "Собрать сет", "Найти дубли", "Экспорт"), labels(listOf(track(1), track(2))))
    }

    @Test
    fun buildSetNeedsTwoTracksAndSitsBeforeDupes() {
        assertFalse("Собрать сет" in labels(listOf(track(1))))
        val two = labels(listOf(track(1), track(2)), dupes = null)
        assertEquals(listOf("Конвертировать", "Собрать сет", "Экспорт"), two)
    }

    @Test
    fun setSheetIsNotSavedAcrossActivityRecreation() {
        val state = ListToolsState(exporting = true)
        state.building = true
        val saved = with(ListToolsState.Saver) { SaverScope { true }.save(state) }
        val restored = ListToolsState.Saver.restore(saved!!)!!
        assertTrue(restored.exporting)
        assertFalse(restored.building)
    }

    @Test
    fun emptyListHasNoItems() {
        assertEquals(emptyList(), labels(emptyList()))
    }

    @Test
    fun convertItemOpensSheetForWholeList() {
        val state = ListToolsState()
        val item = listToolsItems(state, "Список", listOf(track(1), track(2)), dupes = null).first { it.label == "Конвертировать" }
        assertFalse(state.converting)
        item.onClick()
        assertTrue(state.converting)
    }
}
