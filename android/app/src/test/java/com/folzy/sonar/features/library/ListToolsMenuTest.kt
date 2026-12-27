package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlayerController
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
        assertEquals(listOf("Конвертировать", "Экспорт", "Плотность списка"), labels(listOf(track(1)), dupes = null))
        assertEquals(listOf("Конвертировать", "Собрать сет", "Сравнить плейлисты", "Найти дубли", "Экспорт", "Плотность списка"), labels(listOf(track(1), track(2))))
    }

    @Test
    fun compareCapturesSourceAndOwnerButDoesNotRestoreOldProfile() {
        val state = ListToolsState()
        val items = listToolsItems(state, "Список", emptyList(), DupesSource.Liked, ownerGeneration = 42)
        items.single { it.label == "Сравнить плейлисты" }.onClick()
        assertEquals(DupesSource.Liked to 42L, state.comparing)
        val saved = with(ListToolsState.Saver) { SaverScope { true }.save(state) }
        assertTrue(ListToolsState.Saver.restore(saved!!)!!.comparing == null)
    }

    @Test
    fun densityOpensOneChoiceWithoutStartingImportOrChangingTheList() {
        val state = ListToolsState()
        val tracks = listOf(track(1), track(2))
        assertTrue(labels(emptyList(), dupes = null).isEmpty())
        listToolsItems(state, "Список", tracks, null).single { it.label == "Плотность списка" }.onClick()
        assertTrue(state.choosingDensity)
        assertFalse(state.exporting || state.finding || state.converting || state.building)
        val saved = with(ListToolsState.Saver) { SaverScope { true }.save(state) }
        assertTrue(ListToolsState.Saver.restore(saved!!)!!.choosingDensity)
    }

    @Test
    fun buildSetNeedsTwoTracksAndSitsBeforeDupes() {
        assertFalse("Собрать сет" in labels(listOf(track(1))))
        val two = labels(listOf(track(1), track(2)), dupes = null)
        assertEquals(listOf("Конвертировать", "Собрать сет", "Экспорт", "Плотность списка"), two)
    }

    @Test
    fun onlyTheOfflineSetUsesTheSourceBeforeHidingMissingTracks() {
        val pair = listOf(track(1), track(2))
        fun menu(shown: List<Track>) = listToolsItems(
            ListToolsState(), "Список", shown, dupes = null, setTracks = pair,
        ).map { it.label }
        assertEquals(listOf("Собрать сет"), menu(emptyList()))
        assertEquals(listOf("Конвертировать", "Собрать сет", "Экспорт", "Плотность списка"), menu(pair.take(1)))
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
    fun rotationRestoresOnlyTheSameRunningSetAndReadsLegacyState() {
        var active: String? = "set-1"
        val saver = ListToolsState.sessionSaver { active }
        val state = ListToolsState(exporting = true, finding = true, converting = true)
        state.showSet(active)
        val saved = with(saver) { SaverScope { true }.save(state) }!!
        val rotated = saver.restore(saved)!!
        assertTrue(rotated.building && rotated.exporting && rotated.finding && rotated.converting)
        assertEquals("set-1", rotated.session)
        active = null
        assertFalse(saver.restore(saved)!!.building)
        active = "set-2"
        assertFalse(saver.restore(saved)!!.building)
        for (legacy in listOf(listOf(true, false, true), listOf(true, false, true, true))) {
            val restored = saver.restore(legacy)!!
            assertTrue(restored.exporting && restored.converting)
            assertFalse(restored.building || restored.finding)
        }
    }

    @Test
    fun emptyOwnListCanStillBeCompared() {
        assertEquals(listOf("Сравнить плейлисты"), labels(emptyList()))
    }

    @Test
    fun convertItemOpensSheetForWholeList() {
        val state = ListToolsState()
        val item = listToolsItems(state, "Список", listOf(track(1), track(2)), dupes = null).first { it.label == "Конвертировать" }
        assertFalse(state.converting)
        item.onClick()
        assertTrue(state.converting)
    }

    @Test
    fun conversionAndSetStartTheColdPlayerBeforeSendingTheQueue() {
        val events = mutableListOf<String>()
        val tracks = listOf(track(1), track(2), track(1))
        fun play(index: Int) = PlayerController.playFromSheet(
            tracks, index, "Сет", connect = { events.add("connect") },
        ) { list, i, title ->
            assertEquals(tracks, list)
            events.add("$title $i")
        }
        play(0)
        assertEquals(listOf("connect", "Сет 0"), events)
        events.clear()
        play(-1)
        play(tracks.size)
        assertTrue(events.isEmpty())
    }

    @Test fun closedTracksRetainExportAndDeletionButCannotStartConversionOrSet() {
        val full = listOf(track(501), track(900))
        val state = ListToolsState()
        val menu = listToolsItems(state, "Список", full, DupesSource.Playlist("А"),
            setTracks = emptyList(), playable = emptyList())
        assertEquals(listOf("Сравнить плейлисты", "Найти дубли", "Экспорт", "Плотность списка"), menu.map { it.label })
        var current = true
        val old = listToolsItems(state, "Список", full, null, playable = full.take(1), valid = { current })
        current = false
        old.single { it.label == "Конвертировать" }.onClick()
        assertFalse(state.converting)
    }
}
