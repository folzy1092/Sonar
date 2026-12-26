package com.folzy.sonar.features.player.blend

import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.BlendRatingView
import com.folzy.sonar.core.blend.BlendView
import com.folzy.sonar.core.blend.SetEnergy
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
    @Test fun energyEditsSnapToFiveAndChangeOnlyTheDraggedPoint() {
        val curve = SetEnergy(15, 85, 30)
        assertEquals(curve.copy(warmup = 100), EnergyPoint.WARMUP.at(curve, -4f, 64f, 10f))
        assertEquals(curve.copy(peak = 50), EnergyPoint.PEAK.at(curve, 32f, 64f, 10f))
        assertEquals(curve.copy(finish = 0), EnergyPoint.FINISH.at(curve, 82f, 64f, 10f))
        assertEquals(curve.copy(finish = 35), EnergyPoint.FINISH.at(curve, 39f, 64f, 10f))
        assertEquals(curve.copy(peak = 90), EnergyPoint.PEAK.withPercent(curve, 88f))
        assertEquals(curve, EnergyPoint.PEAK.withPercent(curve, Float.NaN))
    }

    @Test
    fun blendChoicesKeepWholeRowsInsideSheetAndAtDoubleFont() {
        assertEquals(3, blendColumns(288f, 1f, 6))
        assertEquals(2, blendColumns(252f, 1f, 6))
        assertEquals(2, blendColumns(288f, 1f, 4))
        assertEquals(1, blendColumns(288f, 2f, 6))
        assertEquals(1, blendColumns(288f, 2f, 3))
        assertEquals(4, blendColumns(480f, 1f, 4))
    }

    private val plan = BlendView.PlanCard(
        kind = BlendKind.BASS, sync = true, sec = 8.0, rank = 1, total = 3, outMs = 185_000.0, inMs = 4_000.0,
        tempoA = 128, tempoB = 126, keyA = "8A", keyB = "9A", endAMs = 193_000.0, overlapMs = 6_000.0, reason = null,
    )

    @Test
    fun stateLineByPhase() {
        assertEquals("Ничего не играет", BlendScreensLogic.stateLine(BlendView.Card.Idle))
        assertEquals("Считаю следующий трек…", BlendScreensLogic.stateLine(BlendView.Card.Counting))
        assertEquals("Нет анализа — будет кроссфейд", BlendScreensLogic.stateLine(BlendView.Card.NoAnalysis))
        assertEquals("Подбираю момент…", BlendScreensLogic.stateLine(BlendView.Card.Waiting))
        assertNull(BlendScreensLogic.stateLine(BlendView.Card.Plan(plan)))
        assertNull(BlendScreensLogic.stateLine(BlendView.Card.Off))
    }

    @Test
    fun planLinesReadLikeOnIphone() {
        val lines = BlendScreensLogic.planLines(plan, "Один", "Два")
        assertTrue(lines.head.contains("бит в бит"))
        assertTrue(lines.head.endsWith("момент 1 из 3"))
        assertTrue(lines.head.contains("8 с"))
        assertEquals("Один: 3:05–3:13\nДва: с 0:04", lines.route)
        assertEquals(listOf("Звучат вместе: 6 с", "Темп треков: 128 / 126 BPM", "Тональности: 8A / 9A"), lines.detail)
        val missing = BlendScreensLogic.planLines(plan.copy(keyA = null, keyB = null, overlapMs = null), "Один", "Два")
        assertEquals(listOf("Темп треков: 128 / 126 BPM"), missing.detail)
        assertEquals("Тональность «Два»: 9A", BlendScreensLogic.planLines(plan.copy(keyA = null), "Один", "Два").detail.last())
    }

    @Test
    fun cardButtonsFollowThePlan() {
        val noAnalysis = BlendScreensLogic.cardButtons(BlendView.Card.NoAnalysis, planned = false, running = false)
        assertTrue(noAnalysis.retry)
        assertFalse(noAnalysis.canSwap)
        assertFalse(noAnalysis.canPreview)
        val ready = BlendScreensLogic.cardButtons(BlendView.Card.Plan(plan), planned = true, running = false)
        assertFalse(ready.retry)
        assertTrue(ready.canSwap)
        assertTrue(ready.canPreview)
        val single = BlendScreensLogic.cardButtons(BlendView.Card.Plan(plan.copy(total = 1)), planned = true, running = true)
        assertFalse(single.canSwap)
        assertFalse(single.canPreview)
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
        assertTrue(BlendScreensLogic.endsPartyWhenOff(on = false, partyActive = true))
        assertFalse(BlendScreensLogic.endsPartyWhenOff(on = true, partyActive = true))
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
    fun cutLabelMarksRecommended() {
        assertTrue(BlendScreensLogic.cutLabel(16.0).recommended)
        assertEquals("16 с, рекомендуется", BlendScreensLogic.cutLabel(16.0).text)
        assertFalse(BlendScreensLogic.cutLabel(10.0).recommended)
        assertEquals("10 с", BlendScreensLogic.cutLabel(10.0).text)
    }

    @Test
    fun trackLineExplainsMissingAnalysis() {
        val track = Track(ref = "ym:1", title = "Песня", artist = "Артист")
        assertEquals("Артист — Песня\nсчитается…", BlendScreensLogic.trackLine(track, null, BlendAnalysisState.PENDING, null))
        assertEquals("Артист — Песня\nнет анализа", BlendScreensLogic.trackLine(track, null, BlendAnalysisState.NONE, null))
        assertEquals("Артист — Песня\nсбой", BlendScreensLogic.trackLine(track, null, BlendAnalysisState.FAILED, "сбой"))
    }

    @Test
    fun numberLikePercentG() {
        assertEquals("6", BlendScreensLogic.number(6.0))
        assertEquals("7.5", BlendScreensLogic.number(7.5))
        assertEquals("3:05", BlendScreensLogic.time(185_000.0))
        assertEquals("0:00", BlendScreensLogic.time(Double.NaN))
    }

    @Test
    fun lockedBlendLooksOffExceptFixedTempo() {
        // замок: включённая настройка при закрытом замке выглядит выключенной
        assertFalse(BlendScreensLogic.shownOn(on = true, locked = BlendScreensLogic.blendLocked(deepLocked = true, fixedTempo = false)))
        assertTrue(BlendScreensLogic.shownOn(on = true, locked = BlendScreensLogic.blendLocked(deepLocked = false, fixedTempo = false)))
        // волна «В темпе трека» — не сведение Deep: замок её не трогает
        assertFalse(BlendScreensLogic.blendLocked(deepLocked = true, fixedTempo = true))
        assertFalse(BlendScreensLogic.shownOn(on = false, locked = false))
    }

    @Test fun timedSetShowsTheClosestOverrunAndSeparateOverlapAndTrims() {
        val rows = List(7) { SetRow("sc:$it", 120.0, 0, true, false) }
        val preview = TimedSet(
            result = SetResult(rows, 0, 7), durationMs = 1_140_000.0, dryMs = 1_260_000.0,
            overlapMs = 96_000.0, skippedMs = 24_000.0, remainingMs = 60_000.0, nextMs = 1_300_000.0,
        )
        val lines = BlendScreensLogic.forecastLines(preview, 20, false)
        assertEquals("≈ 19:00 · 7 треков · Осталось 1:00", lines.first())
        assertEquals("Внахлёст 1:36 · Срезы 0:24", lines[1])
        assertEquals("Без переходов 21:00 (+2:00)", lines[2])
        assertEquals("Ещё один трек даст 21:40, на 1:40 дольше цели.", lines[3])
        val none = preview.copy(result = SetResult(emptyList(), 0, 0), nextMs = null)
        assertEquals(listOf("Нет доступных треков с известной длительностью."), BlendScreensLogic.forecastLines(none, 20, false))
        assertTrue(BlendScreensLogic.forecastLines(preview, 20, true).last().contains("перемешивание"))
    }
}
