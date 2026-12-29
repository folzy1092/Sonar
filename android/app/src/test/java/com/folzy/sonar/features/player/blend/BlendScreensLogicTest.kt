package com.folzy.sonar.features.player.blend

import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.BlendRatingView
import com.folzy.sonar.core.blend.SetResult
import com.folzy.sonar.core.blend.SetRow
import com.folzy.sonar.playback.blend.TimedSet
import com.folzy.sonar.core.blend.TransitionMode
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class BlendScreensLogicTest {
    @Test
    fun blendChoicesKeepWholeRowsInsideSheetAndAtDoubleFont() {
        assertEquals(3, blendColumns(288f, 1f, 6))
        assertEquals(2, blendColumns(252f, 1f, 6))
        assertEquals(2, blendColumns(288f, 1f, 4))
        assertEquals(1, blendColumns(288f, 2f, 6))
        assertEquals(1, blendColumns(288f, 2f, 3))
        assertEquals(4, blendColumns(480f, 1f, 4))
    }

    @Test
    fun partyButtonNeedsTwoTracksUnlessRunning() {
        val idle = BlendScreensLogic.partyButton(active = false, queueSize = 1, contextTitle = null)
        assertFalse(idle.enabled)
        assertEquals("Свести в сет", idle.title)
        assertEquals("Очередь", idle.startName)
        val ready = BlendScreensLogic.partyButton(active = false, queueSize = 2, contextTitle = "Вечер")
        assertTrue(ready.enabled)
        assertEquals("Вечер", ready.startName)
        val running = BlendScreensLogic.partyButton(active = true, queueSize = 0, contextTitle = "Вечер")
        assertTrue(running.enabled)
        assertEquals("Закончить сет", running.title)
    }

    @Test
    fun blendIsOnBySettingOrRunningParty() {
        assertTrue(BlendScreensLogic.isOn(true, null, null))
        assertFalse(BlendScreensLogic.isOn(false, null, "Вечер"))
        assertFalse(BlendScreensLogic.isOn(false, "Вечер", "Другое"))
        assertTrue(BlendScreensLogic.isOn(false, "Вечер", "Вечер"))
    }

    @Test
    fun transitionModeSwitchesSettings() {
        assertEquals(TransitionMode.BLEND, BlendScreensLogic.modeOf(true, 6.0))
        assertEquals(TransitionMode.CROSSFADE, BlendScreensLogic.modeOf(false, 4.0))
        assertEquals(TransitionMode.NORMAL, BlendScreensLogic.modeOf(false, 0.0))
        val crossfade = BlendScreensLogic.pick(TransitionMode.CROSSFADE, 0.0)
        assertFalse(crossfade.blend)
        assertTrue(crossfade.crossfade > 0)
        val blend = BlendScreensLogic.pick(TransitionMode.BLEND, 7.0)
        assertTrue(blend.blend)
        assertEquals(7.0, blend.crossfade)
        val normal = BlendScreensLogic.pick(TransitionMode.NORMAL, 7.0)
        assertFalse(normal.blend)
        assertEquals(0.0, normal.crossfade)
        assertEquals(1, BlendScreensLogic.crossfadeShown(0.2))
        assertEquals(12, BlendScreensLogic.crossfadeShown(30.0))
        assertEquals(6, BlendScreensLogic.crossfadeShown(5.6))
    }

    @Test
    fun onlyBlendModeIsDisabledByRemoteFlagOrDeepLock() {
        for (off in listOf(false, true)) for (locked in listOf(false, true)) {
            val disabled = BlendScreensLogic.disabledModes(off, locked)
            assertFalse(TransitionMode.NORMAL.name in disabled)
            assertFalse(TransitionMode.CROSSFADE.name in disabled)
            assertEquals(off || locked, TransitionMode.BLEND.name in disabled)
        }
    }

    @Test
    fun rateRowOnlyWhileQuestionIsOpen() {
        assertNull(BlendScreensLogic.rateRow(BlendRatingView()))
        val row = BlendScreensLogic.rateRow(BlendRatingView(BlendDone("a", "b", BlendKind.ECHO), answer = 1))
        assertEquals(1, row?.chosen)
        assertEquals("Хороший переход", BlendScreensLogic.rateDescription(1))
        assertEquals("Плохой переход", BlendScreensLogic.rateDescription(-1))
    }

    @Test
    fun setSummaryByResult() {
        assertNull(BlendScreensLogic.setSummary(null))
        assertEquals("Анализа нет ни у одного трека, порядок как был", BlendScreensLogic.setSummary(SetResult(emptyList(), 0, 0)))
        assertEquals("Гладкий сет", BlendScreensLogic.setSummary(SetResult(emptyList(), 0, 5)))
        assertEquals("Есть скачки: 2 перехода", BlendScreensLogic.setSummary(SetResult(emptyList(), 2, 5)))
        assertNull(BlendScreensLogic.cutNote(0, 100))
        assertEquals("В сет берутся первые 100 треков, ещё 12 не вошли", BlendScreensLogic.cutNote(12, 100))
    }

    @Test
    fun trackLineExplainsMissingAnalysis() {
        val track = Track(ref = "ym:1", title = "Песня", artist = "Артист")
        assertEquals("Артист — Песня\nсчитается…", BlendScreensLogic.trackLine(track, null, BlendAnalysisState.PENDING, null))
        assertEquals("Артист — Песня\nнет анализа", BlendScreensLogic.trackLine(track, null, BlendAnalysisState.NONE, null))
        assertEquals("Артист — Песня\nсбой", BlendScreensLogic.trackLine(track, null, BlendAnalysisState.FAILED, "сбой"))
    }

    @Test
    fun formatsDuration() {
        assertEquals("3:05", BlendScreensLogic.time(185_000.0))
        assertEquals("0:00", BlendScreensLogic.time(Double.NaN))
    }

    @Test fun timedSetShowsTheClosestOverrun() {
        val rows = List(7) { SetRow("sc:$it", 120.0, 0, true, false) }
        val preview = TimedSet(
            result = SetResult(rows, 0, 7), durationMs = 1_140_000.0, dryMs = 1_260_000.0,
            overlapMs = 96_000.0, skippedMs = 24_000.0, remainingMs = 60_000.0, nextMs = 1_300_000.0,
        )
        val lines = BlendScreensLogic.forecastLines(preview, 20, false)
        assertEquals("≈ 19:00 · 7 треков · Осталось 1:00", lines.first())
        assertEquals("Ещё один трек даст 21:40, на 1:40 дольше цели.", lines.single { it.startsWith("Ещё один трек") })
        val none = preview.copy(result = SetResult(emptyList(), 0, 0), nextMs = null)
        assertEquals(listOf("Нет доступных треков с известной длительностью."), BlendScreensLogic.forecastLines(none, 20, false))
        assertTrue(BlendScreensLogic.forecastLines(preview, 20, true).last().contains("перемешивание"))
    }
}
