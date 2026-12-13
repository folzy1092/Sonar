package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.max
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// Контроллер сведения на Android (docs/BLEND.md §6, §13, §14) — порт `ios/SonarTests/BlendControllerTests.swift` ↔
// `controller.test.ts`; менять во всех местах: преролл и тихий старт B, A текущий до промоута, промоут без `load()`,
// пауза, «Следующий», ошибка B, откат при поздней загрузке, фаза сходится, выключение не рвёт идущий переход,
// «Другой момент», «К переходу». Стенд — `BlendControllerRig.kt`.

class BlendControllerTest {
    private val step = RIG_STEP

    private fun <T> need(v: T?): T = assertNotNull(v)

    @Test
    fun notTakenWithoutAnalysisShortTrackNoNextOrDisabled() {
        val s = Rig()
        val base = BlendConsider("a", "b", s.deckA, 0.0, 200_000.0, true, 1.0, false)
        val cases = listOf(
            base.copy(a = "x"),
            base.copy(durMs = 30_000.0),
            base.copy(enabled = false),
            base.copy(b = null),
        )
        for (c in cases) assertFalse(s.ctl.consider(c))
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
    }

    @Test
    fun fullRunSilentBPromoteWithoutLoadThenRest() {
        val s = Rig()
        s.toPreroll()
        assertEquals(listOf(true), s.held)
        assertEquals(1, s.loads)
        val plan = need(s.ctl.current).plan
        assertEquals(BlendKind.BASS, plan.kind)
        var maxEarlyGain = 0.0
        s.until {
            val b = s.deckB
            if (s.bPlaying && s.deckA.currentTime * 1000 < plan.outMs && b != null) {
                maxEarlyGain = max(maxEarlyGain, b.gain)
            }
            s.promoted.isNotEmpty()
        }
        // до начала перехода B уже играет (синк сходится), но не слышен
        assertTrue(maxEarlyGain < 0.05)
        assertEquals(1, s.loads)
        assertEquals(1, s.promoted.size)
        val first = s.promoted.first()
        assertSame(s.deckB, first.deck)
        assertTrue(first.listenedMs > 1000)
        // доведённый переход просят оценить
        assertEquals("a", s.ctl.done?.from)
        assertEquals("b", s.ctl.done?.to)
        assertEquals(plan.kind, s.ctl.done?.kind)
        // сведения для суточной сводки (RELEASE_1.0 §Д): вид, длина, «бит в бит», темпы и тона
        val stat = need(s.ctl.done).stat
        assertEquals(plan.kind.raw, stat.kind)
        assertEquals(plan.bars * 240.0 / plan.tempoA, stat.lenSec, 1e-9)
        assertEquals(plan.sync, stat.beatmatch)
        assertEquals(128.0, stat.bpmA)
        assertEquals(128.0, stat.bpmB)
        assertEquals(plan.shift, stat.shift, 0.0)
        assertTrue(s.deckA.currentTime * 1000 >= plan.endAMs - 60)
        s.advance(1.0)
        assertTrue(s.released.any { it === s.deckA })
        assertTrue(s.deckA.isPaused)
        s.advance(1.0)
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertEquals(listOf(true, false), s.held)
        assertTrue(s.bPlaying)
        val b = need(s.deckB)
        assertEquals(1.0, b.rate, 0.0)
        assertEquals(1.0, b.shift, 0.0)
        s.advance(3.0)
        assertEquals(1.0, b.gain, 1e-6)
    }

    @Test
    fun phaseConvergesAfterThirtyMsDrift() {
        val s = Rig(RigSetup(bpmB = 126.0))
        s.toPreroll()
        s.until { s.bPlaying }
        s.advance(0.5)
        val b = need(s.deckB)
        b.currentTime += 0.03
        s.advance(step)
        assertTrue(s.ctl.phaseErrMs > 20)
        s.advance(3.0)
        assertTrue(s.promoted.isEmpty())
        assertTrue(abs(s.ctl.phaseErrMs) <= 10)
    }

    @Test
    fun bigPhaseErrorSeeksInsteadOfChasingByRate() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        b.currentTime += 0.5
        s.advance(step)
        s.advance(step)
        assertTrue(abs(s.ctl.phaseErrMs) < 30)
    }

    /**
     * Перемотка B — через `blendSeek` (провал громкости 10 мс внутри дека), цель — `want + base * 10` мс:
     * сразу после неё B опережает сетку ровно на эти 10 мс.
     */
    @Test
    fun phaseSeekGoesThroughDipWithTenMsLead() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        assertTrue(b.seekTargets.isEmpty())
        b.currentTime += 0.5
        s.advance(step)
        assertEquals(1, b.seekTargets.size)
        s.advance(step)
        assertEquals(1, b.seekTargets.size)
        // `base` ≈ 1 при одинаковом темпе
        assertEquals(BlendController.DIP_SEC * 1000, s.ctl.phaseErrMs, 2.0)
    }

    /** Скорость дека не трогаем при разнице меньше 0,1 %: на каждом тике это дёргает звук. */
    @Test
    fun rateIsSetOnlyWhenOffByMoreThanTenthOfPercent() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        s.advance(1.0)
        val b = need(s.deckB)
        val base = b.rate
        b.rate = base * 1.0005
        val written = b.rateWrites
        s.advance(step)
        assertEquals(written, b.rateWrites)
        assertEquals(base * 1.0005, b.rate, 0.0)
        b.rate = base * 1.002
        s.advance(step)
        assertEquals(base, b.rate, base * 1e-6)
    }

    /** Журнал перехода зовётся с тика контроллера, даже когда A стоит на паузе и его тик в плеере молчит. */
    @Test
    fun tickCallsTraceEvenWhenAPaused() {
        val s = Rig()
        s.toPreroll()
        s.deckA.pause()
        val before = s.traces
        s.advance(1.0, player = false)
        assertTrue(s.traces - before >= 15)
    }

    /** Медленная перемотка (0,3 с) не уходит в петлю «перемотка отменяет перемотку»: не больше `MAX_SEEKS`. */
    @Test
    fun slowSeekDoesNotLoopAndCapsSeeks() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        b.currentTime += 0.5 // дрейф на полсекунды
        b.seekFreezeSec = 0.3
        val start = b.seeks
        s.until(60.0) { s.promoted.isNotEmpty() }
        assertTrue(b.seeks - start > 0, "большой уход — перемотка была")
        assertTrue(b.seeks - start <= BlendController.MAX_SEEKS)
    }

    @Test
    fun pauseStopsBAndResumePlaysB() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        s.deckA.pause()
        s.ctl.pause()
        val b = need(s.deckB)
        assertTrue(b.isPaused)
        val at = b.currentTime
        s.advance(2.0)
        assertEquals(at, b.currentTime, 0.0)
        assertTrue(s.promoted.isEmpty())
        s.deckA.play()
        s.ctl.resume()
        s.advance(step)
        assertFalse(b.isPaused)
    }

    @Test
    fun cancelBeforePromoteFadesBAndRestoresA() {
        val s = Rig(RigSetup(bpmB = 124.0))
        s.toPreroll()
        s.until { s.bPlaying }
        s.advance(3.0)
        assertNotEquals(1.0, s.deckA.rate)
        s.ctl.cancel()
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertEquals(false, s.held.last())
        assertEquals(1.0, s.deckA.rate, 0.0)
        s.advance(0.3, player = false)
        assertEquals(1.0, s.deckA.gain, 1e-9)
        s.advance(0.1, player = false)
        val b = need(s.deckB)
        assertTrue(s.released.any { it === b })
        assertTrue(s.promoted.isEmpty())
        // сорванный переход оценить не просят
        assertNull(s.ctl.done)
    }

    @Test
    fun nextBeforeBStartsIsPlainSkip() {
        val s = Rig()
        s.toPreroll()
        assertFalse(s.ctl.finishNow())
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertTrue(s.promoted.isEmpty())
    }

    @Test
    fun nextWhileBPlaysPromotesAndFadesA() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        assertTrue(s.ctl.finishNow())
        assertEquals(1, s.promoted.size)
        assertEquals(BlendRamp.gain(0.0, BlendController.CANCEL_SEC), s.deckA.ramps.last())
        // A гаснет за 300 мс; на 300-й мс его отпускают и кладут цепочку в покой (дек уже на паузе)
        s.advance(0.25, player = false)
        assertTrue(s.deckA.gain < 0.2)
        s.advance(0.25, player = false)
        assertTrue(s.released.any { it === s.deckA })
        assertTrue(s.deckA.isPaused)
    }

    @Test
    fun nextAfterPromoteAbortRestsBothChains() {
        val s = Rig(RigSetup(type = BlendType.ECHO))
        s.toPreroll()
        s.until { s.promoted.isNotEmpty() }
        assertEquals(BlendPhase.PROMOTING, s.ctl.phase)
        assertFalse(s.ctl.finishNow())
        s.ctl.abort()
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertTrue(s.released.any { it === s.deckA })
        val b = need(s.deckB)
        assertEquals(1.0, s.deckA.gain, 0.0)
        assertEquals(1.0, b.gain, 0.0)
        assertEquals(1.0, b.shift, 0.0)
        assertEquals(listOf(true, false), s.held)
    }

    @Test
    fun delayedReleaseOfOldBDoesNotTouchNewPreroll() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        val old = need(s.deckB)
        s.ctl.cancel()
        s.ctl.abort()
        assertFalse(s.released.any { it === old })
        s.deckA.currentTime = 60.0
        s.advance(step)
        while (s.ctl.phase == BlendPhase.PLANNED) {
            s.deckA.currentTime += 0.5
            s.advance(step)
        }
        assertEquals(1, s.released.size)
        assertSame(old, s.released.first())
        s.advance(1.0)
        assertEquals(1, s.released.size)
        assertSame(old, s.released.first())
    }

    @Test
    fun bErrorBeforePromoteKeepsAAndSkipsPair() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        assertTrue(s.ctl.onDeckError(b))
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertFalse(s.deckA.isPaused)
        assertFalse(s.consider())
    }

    @Test
    fun lateLoadFallsBackToCrossfade() {
        val s = Rig(RigSetup(loadDelaySec = 12.0))
        val fallbacks = ArrayList<com.folzy.sonar.core.telemetry.TransitionStat>()
        s.ctl.onFallback = { fallbacks.add(it) }
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.FALLBACK }
        // в суточную сводку уходит один сброс в кроссфейд, с планом, который не вышел
        assertEquals(1, fallbacks.size)
        assertEquals(BlendKind.BASS.raw, fallbacks.first().kind)
        assertTrue(s.promoted.isEmpty())
        assertEquals(listOf(true, false), s.held)
        assertEquals(1, s.released.size)
        assertFalse(s.consider())
    }

    @Test
    fun disablingDuringTransitionLetsItFinish() {
        val s = Rig()
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.RUNNING }
        s.enabled = false
        s.until { s.promoted.isNotEmpty() }
        assertEquals(1, s.promoted.size)
    }

    @Test
    fun cancelWhileShiftSettlesKeepsBGainAndPitch() {
        val s = Rig(RigSetup(loudB = -6.0, keyB = 2))
        s.toPreroll()
        s.until { s.held.size == 2 }
        // рампы B после перехода: 1 с к своей громкости и 2 с к полной (запас на шаг)
        s.advance(3.1)
        assertEquals(BlendPhase.PROMOTING, s.ctl.phase)
        val b = need(s.deckB)
        assertEquals(1.0, b.gain, 1e-6)
        s.ctl.cancel()
        s.advance(0.3, player = false)
        assertEquals(1.0, b.gain, 1e-6)
        assertEquals(listOf(true, false), s.held)
    }

    @Test
    fun bRemovedFromQueueDuringTransitionFadesOut() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        s.nextRef = "c"
        s.advance(step)
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        s.advance(1.0)
        assertTrue(s.promoted.isEmpty())
        val b = need(s.deckB)
        assertTrue(s.released.any { it === b })
    }

    @Test
    fun anotherMomentTakesNextPlanAndKeepsItAfterSeek() {
        val s = Rig()
        s.deckA.currentTime = 60.0
        s.advance(step)
        val first = need(s.ctl.next)
        assertEquals(1, first.rank)
        assertTrue(first.total > 1)
        assertTrue(s.ctl.another())
        val second = need(s.ctl.next)
        assertTrue(second.rank > 1)
        assertFalse(BlendController.sameMoment(first.plan, second.plan))
        // перемотка сбрасывает план, следующий расчёт берёт выбранный момент
        s.ctl.cancel()
        assertNull(s.ctl.next)
        s.deckA.currentTime = 61.0
        s.advance(step)
        val again = need(s.ctl.next)
        assertEquals(second.plan.outMs, again.plan.outMs, 0.0)
        assertEquals(second.plan.inMs, again.plan.inMs, 0.0)
    }

    @Test
    fun anotherMomentDuringPrerollRebuildsPair() {
        val s = Rig()
        s.toPreroll()
        val before = need(s.ctl.next).plan
        assertTrue(s.ctl.another())
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        s.advance(step)
        val after = need(s.ctl.next).plan
        assertNotEquals(before, after)
    }

    @Test
    fun previewStandsEightSecondsBeforeBStartSamePlan() {
        for (bpm in listOf(128.0, 64.0)) {
            val s = Rig(RigSetup(bpmA = bpm, bpmB = bpm))
            s.deckA.currentTime = 30.0
            s.advance(step)
            val plan = need(s.ctl.next).plan
            val at = need(s.ctl.previewAtMs())
            val barMs = 240_000 / bpm
            val startBar = BlendTimeline.startBar(plan, BlendFixtures.track("b", bpm = bpm))
            assertEquals(plan.outMs + startBar * barMs - 8000, at, 1e-6, "$bpm")
            s.ctl.cancel()
            s.deckA.currentTime = at / 1000
            s.advance(step)
            assertEquals(plan.outMs, need(s.ctl.next).plan.outMs, 0.0, "$bpm")
            assertFalse(s.ctl.failedFor("a", "b"))
        }
    }

    @Test
    fun anotherAndPreviewOffOnceRunning() {
        val s = Rig()
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.RUNNING }
        assertFalse(s.ctl.another())
        assertNull(s.ctl.previewAtMs())
    }

    @Test
    fun bErrorMarksPairForCrossfadeCard() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        assertFalse(s.ctl.failedFor("a", "b"))
        s.ctl.onDeckError(need(s.deckB))
        assertTrue(s.ctl.failedFor("a", "b"))
        assertFalse(s.ctl.failedFor("a", "c"))
    }

    @Test
    fun disablingBeforeBStartsDropsPlanQuietly() {
        val s = Rig(RigSetup(loadDelaySec = 5.0))
        s.toPreroll()
        s.enabled = false
        s.advance(step)
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertEquals(listOf(true, false), s.held)
    }

    @Test
    fun semitoneRatio() {
        assertEquals(2.0, BlendController.ratio(12.0), 1e-12)
        assertEquals(1.0, BlendController.ratio(0.0), 0.0)
    }
}
