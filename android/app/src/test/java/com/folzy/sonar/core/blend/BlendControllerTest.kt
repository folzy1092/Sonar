package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.max
import com.folzy.sonar.playback.SoundMath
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

    private fun upgrade(rig: Rig, ref: String) {
        val old = BlendFixtures.track(ref)
        rig.replaceAnalysis(old.copy(version = 2, bars = old.bars.copy(kicks = old.bars.low.map { 0x1111 })))
    }

    @Test
    fun upgradedMapRevisitsPlannedOrRejectedPairOnlyOnce() {
        val rig = Rig()
        rig.deckA.currentTime = 60.0
        assertTrue(rig.consider())
        for ((i, ref) in listOf("a", "b").withIndex()) {
            upgrade(rig, ref)
            assertTrue(rig.consider())
            assertTrue(rig.consider())
            assertEquals(i + 2, rig.analysisOfA)
            assertEquals(0, rig.loads)
        }

        val missing = Rig()
        missing.deckA.currentTime = missing.durMs / 1000 - 1
        assertFalse(missing.consider())
        missing.deckA.currentTime = 60.0
        assertFalse(missing.consider())
        upgrade(missing, "b")
        assertTrue(missing.consider())
        assertEquals(2, missing.analysisOfA)
    }

    @Test
    fun upgradedMapsCannotReschedulePreroll() {
        val rig = Rig(RigSetup(type = BlendType.AUTO))
        rig.toPreroll()
        val original = need(rig.ctl.current).plan
        val planned = rig.analysisOfA
        for (ref in listOf("a", "b")) upgrade(rig, ref)
        rig.consider()
        assertSame(original, need(rig.ctl.current).plan)
        assertEquals(BlendPhase.PREROLLING, rig.ctl.phase)
        assertEquals(1, rig.loads)
        assertEquals(planned, rig.analysisOfA)
        assertTrue(rig.released.isEmpty())
    }

    /**
     * Плана нет (A уже у конца): пара не пересчитывается на каждом тике, но и не помечается навсегда —
     * новая настройка или отмена (перемотка) дают план снова (как ПК `noPlan`).
     */
    @Test
    fun noPlanIsKeyedBySettingsAndClearedByCancel() {
        val rig = Rig(RigSetup(type = BlendType.SMOOTH, timing = BlendTiming.StartBefore(20.0), lengthSec = 6.0))
        rig.deckA.currentTime = rig.durMs / 1000 - 1
        rig.consider()
        assertNull(rig.ctl.next)
        assertTrue(rig.ctl.failedFor("a", "b"))
        val planned = rig.analysisOfA
        rig.deckA.currentTime = 60.0
        assertFalse(rig.consider())
        assertEquals(planned, rig.analysisOfA, "тот же ключ — без пересчёта")
        rig.editSettings = { it.copy(lengthSec = 8.0) }
        assertTrue(rig.consider())
        assertNotNull(rig.ctl.next)
        assertFalse(rig.ctl.failedFor("a", "b"))

        val again = Rig(RigSetup(type = BlendType.SMOOTH, timing = BlendTiming.Auto, lengthSec = 6.0))
        again.deckA.currentTime = again.durMs / 1000 - 1
        again.consider()
        assertTrue(again.ctl.failedFor("a", "b"))
        again.deckA.currentTime = 60.0
        again.ctl.cancel()
        assertTrue(again.consider())
        assertNotNull(again.ctl.next)
    }

    /** Текст пришёл позже плана: ещё не начатый план собирается заново с вокалом; «Срез по лимиту» текст не спрашивает. */
    @Test
    fun lateLyricsReplanNotStartedPlan() {
        val rig = Rig(RigSetup(type = BlendType.SMOOTH, timing = BlendTiming.Auto, lengthSec = 6.0))
        rig.deckA.currentTime = 60.0
        assertTrue(rig.consider())
        assertTrue(rig.consider())
        val planned = rig.analysisOfA
        assertEquals("a" to rig.durMs, rig.vocalQueries.first())
        assertEquals(listOf("a", "b", "a", "b"), rig.vocalQueries.map { it.first })
        rig.vocalSnapshot = BlendVocalSnapshot(
            1, BlendVocalTiming(0.88, listOf(BlendVocalTiming.Span(100_000.0, 104_000.0, BlendVocalTiming.Role.MAIN))),
        )
        assertTrue(rig.consider())
        assertEquals(planned + 1, rig.analysisOfA, "новая версия текста — новый план")
        assertTrue(rig.consider())
        assertEquals(planned + 1, rig.analysisOfA, "та же версия — план остаётся")
        assertNotNull(rig.ctl.next)

        val cut = Rig(RigSetup(type = BlendType.SMOOTH, timing = BlendTiming.CutLimit, lengthSec = 6.0))
        cut.deckA.currentTime = 60.0
        cut.consider()
        assertTrue(cut.vocalQueries.isEmpty())
    }

    @Test
    fun lateVocalsOfBAffectOnlyUncommittedAutoPairOrNoPlan() {
        val auto = RigSetup(type = BlendType.AUTO, timing = BlendTiming.Auto, bpmA = 100.0, bpmB = 71.0)
        val firstWord = BlendVocalSnapshot(
            1, BlendVocalTiming(0.9, listOf(BlendVocalTiming.Span(100.0, 2600.0, BlendVocalTiming.Role.MAIN))),
        )
        val before = Rig(auto)
        before.deckA.currentTime = 60.0
        before.consider()
        before.vocalB = firstWord
        before.consider()
        before.consider()
        assertEquals(2, before.analysisOfA, "100→71, поздний текст B учитывается один раз")
        assertTrue(need(before.ctl.next).plan.inMs <= 100)
        assertEquals(need(before.analysis("b")).durationMs, before.vocalQueries.last().second)
        before.vocalB = null
        before.consider()
        assertEquals(3, before.analysisOfA, "снятие разметки B меняет план")

        val missing = Rig(auto)
        missing.deckA.currentTime = missing.durMs / 1000 - 1
        missing.consider()
        missing.deckA.currentTime = 60.0
        missing.consider()
        assertEquals(1, missing.analysisOfA)
        assertNull(missing.ctl.next)
        missing.vocalB = firstWord
        missing.consider()
        assertEquals(2, missing.analysisOfA, "поздний B снимает прежний отказ")
        assertNotNull(missing.ctl.next)
    }

    @Test
    fun prerollIgnoresLateLyricsAndRatingsButAllowsExplicitCancellation() {
        val locked = Rig(RigSetup(type = BlendType.AUTO, timing = BlendTiming.Auto, bpmA = 100.0, bpmB = 71.0))
        locked.toPreroll()
        val original = need(locked.ctl.current).plan
        val queries = locked.vocalQueries.size
        val firstWord = BlendVocalSnapshot(
            1, BlendVocalTiming(0.9, listOf(BlendVocalTiming.Span(100.0, 2600.0, BlendVocalTiming.Role.MAIN))),
        )
        locked.vocalB = firstWord
        locked.vocalSnapshot = firstWord
        locked.editSettings = { it.copy(ratings = mapOf(BlendKind.FILTER to -1.0)) }
        locked.consider()
        assertEquals(original, locked.ctl.current?.plan)
        assertEquals(BlendPhase.PREROLLING, locked.ctl.phase)
        assertEquals(1, locked.loads)
        assertTrue(locked.released.isEmpty())
        assertEquals(1, locked.analysisOfA)
        assertEquals(queries, locked.vocalQueries.size)
        locked.enabled = false
        locked.consider()
        assertNull(locked.ctl.current)
        assertEquals(1, locked.released.size)
    }

    @Test
    fun fixedTempoKeepsOneTargetAcrossCandidatesAndHandoff() {
        val target = need(BlendFixedTempoTarget.of(BlendFixtures.track("a", bpm = 150.0), 1.0))
        for (bpm in listOf(145.0, 156.0, 149.7, 152.0, 144.0, 158.0, 143.0, 148.0, 155.0, 151.0)) {
            val factor = need(target.rate(BlendFixtures.track("next", bpm = bpm)))
            assertEquals(150.0, bpm * factor, 1e-8)
        }
        val half = Rig(RigSetup(tempoTarget = target, bpmA = 150.0, bpmB = 75.0))
        assertFalse(half.consider())
        val valid = Rig(RigSetup(tempoTarget = target, bpmA = 150.0, bpmB = 145.0))
        valid.toPreroll()
        valid.until { valid.promoted.isNotEmpty() }
        val deck = valid.promoted.first().deck
        assertTrue(deck.preservesPitch)
        assertEquals(150.0 / 145, deck.rate, 1e-8)
        assertEquals(1.0, valid.deckA.rate, 1e-8)
    }

    @Test
    fun missedRequestedMomentUsesLateLegacyPlan() {
        val explicit = Rig(RigSetup(type = BlendType.SMOOTH, timing = BlendTiming.StartBefore(45.0), cutSec = 45.0, lengthSec = 6.0))
        val original = Rig(RigSetup(type = BlendType.SMOOTH, timing = BlendTiming.CutLimit, cutSec = 45.0, lengthSec = 6.0))
        for (rig in listOf(explicit, original)) {
            rig.deckA.currentTime = 100.0
            assertTrue(rig.consider())
        }
        val best = need(explicit.ctl.next).plan
        assertEquals(need(original.ctl.next).plan, best)
        assertNull(best.timingReason)
    }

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

    /** Пока B тихий («Плавный»: первые ~0,8 с он под порогом слышимости), мелкий уход фазы догоняется скоростью. */
    @Test
    fun phaseConvergesWhileBIsQuiet() {
        val s = Rig(RigSetup(type = BlendType.SMOOTH, bpmB = 126.0))
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        b.currentTime += 0.02
        s.advance(step)
        assertTrue(s.ctl.phaseErrMs > 15)
        s.advance(1.1)
        assertTrue(b.gain < BlendController.AUDIBLE_GAIN)
        assertTrue(s.promoted.isEmpty())
        assertTrue(abs(s.ctl.phaseErrMs) <= 10)
        assertTrue(b.seekTargets.isEmpty())
    }

    @Test
    fun bigPhaseErrorSeeksQuietBInsteadOfChasingByRate() {
        val s = Rig(RigSetup(type = BlendType.SMOOTH))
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
        val s = Rig(RigSetup(type = BlendType.SMOOTH))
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

    /** Скорость тихого B не трогаем при разнице меньше 0,3 %: каждая запись — дыра в звуке. */
    @Test
    fun rateIsSetOnlyWhenOffByMoreThanThirdOfPercent() {
        val s = Rig(RigSetup(type = BlendType.SMOOTH))
        s.toPreroll()
        s.until { s.bPlaying }
        s.advance(0.3)
        val b = need(s.deckB)
        assertTrue(b.gain < BlendController.AUDIBLE_GAIN)
        val base = b.rate
        b.rate = base * 1.002
        val written = b.rateWrites
        s.advance(step)
        assertEquals(written, b.rateWrites)
        assertEquals(base * 1.002, b.rate, 0.0)
        b.rate = base * 1.005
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
        val s = Rig(RigSetup(type = BlendType.SMOOTH))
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
        // темп перехода ровный: A на своей скорости весь переход, ему не пишут вовсе
        assertEquals(1.0, s.deckA.rate, 0.0)
        assertEquals(0, s.deckA.rateWrites)
        s.ctl.cancel()
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertEquals(false, s.held.last())
        assertEquals(1.0, s.deckA.rate, 0.0)
        assertEquals(0, s.deckA.rateWrites)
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
        s.until { s.named("TRANSITION_B_OUTPUT_READY").isNotEmpty() }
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
        s.until { s.named("TRANSITION_B_OUTPUT_READY").isNotEmpty() }
        val b = need(s.deckB)
        assertTrue(s.ctl.onDeckError(b))
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertFalse(s.deckA.isPaused)
        assertFalse(s.consider())
    }

    @Test
    fun bErrorDuringOutputProbeFallsBackOnceAndKeepsA() {
        val s = Rig()
        var fallbacks = 0
        s.ctl.onFallback = { fallbacks++ }
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        assertTrue(s.ctl.onDeckError(b))
        assertEquals(BlendPhase.FALLBACK, s.ctl.phase)
        assertEquals(1, fallbacks)
        assertFalse(s.ctl.onDeckError(b))
        assertTrue(s.promoted.isEmpty())
        assertFalse(s.deckA.isPaused)
        assertEquals(1.0, s.deckA.gain)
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

    // MARK: 1.0.1 — обрыв звука в момент передачи дека и журнал переходов (docs/BLEND_DIAG.md)

    private fun fields(extra: String): Map<String, String> =
        extra.split(' ').mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()

    /** Темп перехода ровный: A без записей скорости весь переход, B с первого тика стоит на темпе A и держит его. */
    @Test
    fun tempoIsHeldNotGlided() {
        val s = Rig(RigSetup(bpmB = 124.0))
        s.toPreroll()
        val plan = need(s.ctl.current).plan
        assertTrue(plan.sync)
        s.until { s.bPlaying }
        val b = need(s.deckB)
        val matched = b.rate
        assertEquals(plan.tempoA * plan.beatRatio / 124.0, matched, 1e-6)
        assertNotEquals(1.0, matched)
        s.until { s.promoted.isNotEmpty() }
        assertEquals(matched, b.rate, 1e-9)
        assertEquals(0, s.deckA.rateWrites, "A менял скорость во время перехода")
    }

    /**
     * Синк 128→124: с момента, как B стал слышимым, и до конца перехода (промоут, `wrapUp`, settle) скорость B не пишется
     * ни разу. Раньше `wrapUp` писал `soundB.rate` — запись `PlaybackParameters` на единственном слышимом деке сливала
     * цепочку звука и обрывала его.
     */
    @Test
    fun rateOfBIsNeverWrittenAfterItBecomesAudibleThroughPromoteAndWrapUp() {
        val s = Rig(RigSetup(bpmB = 124.0))
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        val matched = b.rate
        var audibleWrites: Int? = null
        var ticks = 0
        while (!(s.promoted.isNotEmpty() && s.ctl.phase == BlendPhase.IDLE)) {
            s.advance(step)
            ticks += 1
            if (ticks > 4000) throw RigTimeout()
            if (audibleWrites == null && b.gain >= BlendController.AUDIBLE_GAIN) audibleWrites = b.rateWrites
            audibleWrites?.let { assertEquals(it, b.rateWrites, "скорость слышимого B менялась на тике $ticks, фаза ${s.ctl.phase}") }
        }
        assertNotNull(audibleWrites)
        assertEquals(listOf(true, false), s.held)
        assertEquals(matched, b.rate, 1e-9)
        assertEquals(0, s.deckA.rateWrites)
    }

    /** То же при отмене после промоута и при «Следующий» с играющим B. */
    @Test
    fun cancelAndFinishNowAfterPromoteDoNotWriteRateOfB() {
        for (finish in listOf(false, true)) {
            val s = Rig(RigSetup(type = if (finish) BlendType.BASS else BlendType.ECHO, bpmB = 124.0))
            s.toPreroll()
            val b: FakeDeck
            if (finish) {
                s.until { s.bPlaying }
                s.advance(2.0)
                b = need(s.deckB)
                val writes = b.rateWrites
                assertTrue(s.ctl.finishNow())
                s.advance(2.0, player = false)
                assertEquals(writes, b.rateWrites, "finishNow")
            } else {
                s.until { s.promoted.isNotEmpty() }
                b = need(s.deckB)
                val writes = b.rateWrites
                s.ctl.cancel()
                s.advance(2.0, player = false)
                assertEquals(writes, b.rateWrites, "cancel")
            }
            assertEquals(BlendPhase.IDLE, s.ctl.phase)
        }
    }

    /** Слышимого B не перематываем и скоростью не подстраиваем: даже уход на 300 мс. */
    @Test
    fun audibleBIsNeverSeekedNorRateAdjusted() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        s.until { b.gain >= 0.2 }
        val writes = b.rateWrites
        b.currentTime += 0.3
        s.advance(1.0)
        assertTrue(b.gain >= BlendController.AUDIBLE_GAIN)
        assertTrue(b.seekTargets.isEmpty())
        assertEquals(writes, b.rateWrites)
    }

    /** B, чей слышимый кусок виден в окне перемотки, не мотаем: окно вперёд (`SEEK_LOOKAHEAD_SEC`) тоже считается. */
    @Test
    fun bBecomingAudibleWithinSeekWindowIsNotSeeked() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        // «Басс»: B стартует на такте 0, к концу окна перемотки (0,8 с) он уже громче порога
        b.currentTime += 0.5
        s.advance(0.5)
        assertTrue(b.seekTargets.isEmpty())
    }

    /** «Эхо»: `promoteBar < endBar`, хвост эха A ещё звучит — A не отпускается через 300 мс после промоута. */
    @Test
    fun echoKeepsDeckAUntilWrapUp() {
        val s = Rig(RigSetup(type = BlendType.ECHO))
        s.toPreroll()
        val plan = need(s.ctl.current).plan
        val curves = BlendMix.curvesFor(plan, BlendDeckAutomation.NYQUIST)
        assertTrue(curves.promoteBar < curves.endBar)
        s.until { s.promoted.isNotEmpty() }
        var ticks = 0
        while (s.held.size == 1) {
            assertFalse(s.released.any { it === s.deckA }, "A отпущен до wrapUp, тик $ticks")
            s.advance(step)
            ticks += 1
            if (ticks > 2000) throw RigTimeout()
        }
        // дольше 300 мс: прежний таймер промоута A уже отпустил бы
        assertTrue(ticks > 6, "$ticks")
        s.advance(BlendController.A_REST_SEC + 0.2)
        assertTrue(s.released.any { it === s.deckA })
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
    }

    /** Порядок событий передачи дека, один ID на весь переход, `TRANSITION_STARTED` — первым, `TRANSITION_COMPLETED` — последним. */
    @Test
    fun transitionEventsOrderAndSingleId() {
        val s = Rig()
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.IDLE }
        s.advance(2.0)
        val names = s.timeline
        assertEquals("TRANSITION_STARTED", names.first())
        assertEquals("TRANSITION_COMPLETED", names.last())
        val order = listOf(
            "TRANSITION_STARTED", "TRANSITION_PREROLL_STARTED", "TRANSITION_PREROLL_COMPLETED",
            "TRANSITION_SECOND_DECK_STARTED", "TRANSITION_CROSSFADE_STARTED", "TRANSITION_PROMOTING_STARTED",
            "PROMOTE_STARTED", "PROMOTE_NEW_DECK_ACTIVATED", "PROMOTE_PRIMARY_DECK_SWITCHED", "release:A",
            "PROMOTE_COMPLETED", "TRANSITION_COMPLETED",
        )
        val found = order.map { name -> names.indexOf(name).also { assertTrue(it >= 0, "$name: $names") } }
        assertEquals(found.sorted(), found, "$names")
        assertEquals(1, names.count { it == "TRANSITION_COMPLETED" })
        assertTrue(names.contains("TRANSITION_CROSSFADE_PROGRESS"))
        assertFalse(names.contains("TRANSITION_FAILED"))
        val ids = s.events.map { it.id }.toSet()
        assertEquals(1, ids.size, "$ids")
        val id = ids.first()
        assertTrue(id.startsWith("t") && id.contains("-"), id)
        // каждое событие несёт длительность операции первым полем
        assertTrue(s.events.all { it.extra.startsWith("op=") })
        assertEquals("1", fields(s.named("TRANSITION_PREROLL_COMPLETED").first().extra)["ok"])
        assertFalse(s.events.any { "aborted" in it.extra })
    }

    /** Прогресс — раз в секунду, а не на каждом тике. */
    @Test
    fun progressIsWrittenOncePerSecond() {
        val s = Rig()
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.IDLE }
        val progress = s.named("TRANSITION_CROSSFADE_PROGRESS")
        val startedAt = s.ctl.traceStartedAt
        val lengthSec = s.now() - startedAt
        assertTrue(progress.size > 3 && progress.size <= lengthSec.toInt() + 1, "${progress.size} за $lengthSec с")
        assertTrue(progress.all { "phase=" in it.extra && "gainB=" in it.extra && "phase_ms=" in it.extra })
    }

    /** Второй переход подряд — свой ID. */
    @Test
    fun eachTransitionGetsOwnId() {
        val s = Rig()
        s.toPreroll()
        val first = s.ctl.traceId
        assertTrue(first.isNotEmpty())
        s.ctl.cancel()
        s.deckA.currentTime = 60.0
        s.advance(step)
        while (s.ctl.phase == BlendPhase.PLANNED) {
            s.deckA.currentTime += 0.5
            s.advance(step)
        }
        assertNotEquals(first, s.ctl.traceId)
    }

    /** Отмена до промоута — `TRANSITION_FAILED reason=отмена`, без `TRANSITION_COMPLETED` и без событий передачи. */
    @Test
    fun cancelBeforePromoteEmitsTransitionFailed() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        s.ctl.cancel()
        s.advance(1.0, player = false)
        val failed = s.named("TRANSITION_FAILED")
        assertEquals(1, failed.size, "${s.timeline}")
        assertEquals("отмена", fields(failed[0].extra)["reason"])
        assertEquals(s.events[0].id, failed[0].id)
        assertEquals("TRANSITION_FAILED", s.events.last().name)
        assertFalse(s.timeline.contains("TRANSITION_COMPLETED"))
        assertFalse(s.timeline.any { it.startsWith("PROMOTE") })
    }

    /** Прервали после передачи дека — `TRANSITION_COMPLETED aborted=1` после `PROMOTE_COMPLETED`; до передачи — `FAILED reason=прервано`. */
    @Test
    fun abortReportsCompletedAbortedAfterPromoteAndFailedBefore() {
        val after = Rig(RigSetup(type = BlendType.ECHO))
        after.toPreroll()
        after.until { after.promoted.isNotEmpty() }
        after.ctl.abort()
        val names = after.timeline
        assertEquals("TRANSITION_COMPLETED", names.last(), "$names")
        assertTrue(names.indexOf("PROMOTE_COMPLETED") < names.indexOf("TRANSITION_COMPLETED"))
        assertEquals("1", fields(after.named("TRANSITION_COMPLETED").single().extra)["aborted"])
        assertFalse(names.contains("TRANSITION_FAILED"))

        val before = Rig()
        before.toPreroll()
        before.until { before.bPlaying }
        before.ctl.abort()
        assertEquals("прервано", fields(before.named("TRANSITION_FAILED").single().extra)["reason"])
        assertFalse(before.timeline.contains("TRANSITION_COMPLETED"))
    }

    /** B загрузился поздно: `PREROLL_COMPLETED ok=0` и `TRANSITION_FAILED`. */
    @Test
    fun lateLoadEmitsPrerollFailureAndFailed() {
        val s = Rig(RigSetup(loadDelaySec = 12.0))
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.FALLBACK }
        val ok = s.named("TRANSITION_PREROLL_COMPLETED").single()
        assertEquals("0", fields(ok.extra)["ok"])
        assertEquals("поздняя_загрузка", fields(ok.extra)["reason"])
        assertEquals("поздняя_загрузка", fields(s.named("TRANSITION_FAILED").single().extra)["reason"])
    }

    /** B не загрузился вовсе: одна причина и в `PREROLL_COMPLETED`, и в `FAILED` — как на iPhone. */
    @Test
    fun failedLoadUsesSameReasonInPrerollAndFailed() {
        val s = Rig()
        s.loadFails = true
        s.deckA.currentTime = 60.0
        s.advance(RIG_STEP)
        s.until { s.ctl.phase == BlendPhase.FALLBACK || (s.ctl.phase == BlendPhase.PLANNED && run { s.deckA.currentTime += 0.5; false }) }
        val ok = s.named("TRANSITION_PREROLL_COMPLETED").single()
        assertEquals("0", fields(ok.extra)["ok"])
        assertEquals("загрузка_B_не_вышла", fields(ok.extra)["reason"])
        assertEquals("загрузка_B_не_вышла", fields(s.named("TRANSITION_FAILED").single().extra)["reason"])
    }

    /** Свой несвязанный тон B стоит на деке ДО старта (пока он тихий): после передачи параметры совпадают со `SoundFx`. */
    @Test
    fun deckBGetsOwnPitchBeforeItStarts() {
        val s = Rig()
        s.soundB = BlendSound(rate = 1.0, pitch = 2.0, linked = false)
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        assertEquals(SoundMath.pitchRatio(2.0), b.pitchAtPlay)
        assertEquals(true, b.preservesPitchAtPlay)
        assertEquals(SoundMath.pitchRatio(2.0), b.ownPitchRatio)
    }

    /** Связанный тон идёт за скоростью (`preservesPitch = false`), своего множителя у него нет. */
    @Test
    fun linkedDeckBFollowsSpeedWithoutOwnPitch() {
        val s = Rig()
        s.soundB = BlendSound(rate = 1.0, pitch = 2.0, linked = true)
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        assertEquals(1.0, b.pitchAtPlay)
        assertEquals(false, b.preservesPitchAtPlay)
    }

    /** Сброс плана после передачи дека — не провал (как iPhone `drop`): `FAILED` только до промоута. */
    @Test
    fun dropAfterPromoteDoesNotFailTransition() {
        val s = Rig()
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.PROMOTING }
        s.ctl.drop()
        s.advance(2.0, player = false)
        assertFalse(s.timeline.contains("TRANSITION_FAILED"), "${s.timeline}")
    }

    /** План сбросили, пока B ещё не стал текущим: `FAILED reason=сброс_плана`. */
    @Test
    fun dropBeforePromoteFailsWithPlanReset() {
        val s = Rig()
        s.toPreroll()
        // B ещё грузится/тихий, переход не «started»: выключили сведение — план сброшен
        s.enabled = false
        s.consider()
        assertEquals("сброс_плана", fields(s.named("TRANSITION_FAILED").single().extra)["reason"])
    }

    /** Остановка B пишется в журнал одной строкой на эпизод, с ID перехода и скоростью дека. */
    @Test
    fun frozenSecondDeckDoesNotAdvanceTheQueueAndFallsBackOnce() {
        for (type in listOf(BlendType.SMOOTH, BlendType.FILTER)) {
            val s = Rig(RigSetup(type = type, bpmB = 105.0))
            var fallbacks = 0
            s.ctl.onFallback = { fallbacks++ }
            s.toPreroll()
            s.until { s.bPlaying }
            val b = need(s.deckB)
            b.stallSec = 60.0
            s.advance(1.0)
            assertTrue(s.promoted.isEmpty())
            assertTrue(s.deckA.gain > 0.99, "A ran its fade while B was frozen: $type")
            s.advance(45.0)
            assertTrue(s.promoted.isEmpty(), "frozen B became current: $type")
            assertEquals(1, fallbacks, "$type must fall back exactly once")
            assertFalse(s.released.contains(s.deckA))
        }
    }

    @Test
    fun delayedTickAcceptsOnlyRunningAlignedQuietOutputOnce() {
        val s = Rig(RigSetup(type = BlendType.SMOOTH))
        s.toPreroll()
        s.until { s.bPlaying }
        s.delayedTick(0.70)
        assertEquals(1, s.named("TRANSITION_B_OUTPUT_READY").size)
        s.until { s.promoted.isNotEmpty() }
        s.advance(3.0)
        assertEquals(1, s.promoted.size)
        assertEquals(1, s.named("TRANSITION_SECOND_DECK_STARTED").size)
        assertTrue(s.named("TRANSITION_FAILED").isEmpty())
    }

    @Test
    fun lateOutputWithPhaseErrorNoPcmOrMissedWindowLeavesAPlaying() {
        for (issue in listOf("phase", "silence", "late")) {
            val s = Rig(RigSetup(type = BlendType.SMOOTH))
            s.toPreroll()
            s.until { s.bPlaying }
            val b = need(s.deckB)
            if (issue == "phase") b.currentTime -= 0.45
            if (issue == "silence") b.hasPcm = false
            s.delayedTick(if (issue == "late") 1.0 else 0.70)
            assertEquals(1, s.named("TRANSITION_FAILED").size, issue)
            assertTrue(s.deckA.gain > 0.99)
            assertTrue(s.named("TRANSITION_B_OUTPUT_READY").isEmpty())
            s.advance(1.0)
            assertTrue(s.promoted.isEmpty())
            assertEquals(1, s.named("TRANSITION_SECOND_DECK_STARTED").size)
        }
    }

    @Test
    fun clockAloneIsNotOutputAndForcingTheNextTrackStillFallsBack() {
        val s = Rig()
        var fallbacks = 0
        s.ctl.onFallback = { fallbacks++ }
        s.toPreroll()
        s.until { s.bPlaying }
        val b = need(s.deckB)
        b.hasPcm = false
        val before = b.currentTime
        s.advance(0.20)
        assertTrue(b.currentTime > before)
        assertTrue(s.named("TRANSITION_B_OUTPUT_READY").isEmpty())
        assertFalse(s.ctl.finishNow())
        assertTrue(s.promoted.isEmpty())
        assertEquals(1, fallbacks)
    }

    @Test
    fun previouslyConfirmedBThatStopsRenderingIsNotPromoted() {
        val s = Rig()
        var fallbacks = 0
        s.ctl.onFallback = { fallbacks++ }
        s.toPreroll()
        s.until { s.named("TRANSITION_B_OUTPUT_READY").isNotEmpty() }
        val b = need(s.deckB)
        b.hasPcm = false
        s.advance(1.0)
        assertTrue(s.promoted.isEmpty())
        assertFalse(s.released.contains(s.deckA))
        assertEquals(1, fallbacks)
    }

    @Test
    fun resumeRequiresNewOutputAndDoesNotReusePrePauseConfirmation() {
        val s = Rig()
        s.toPreroll()
        s.until { s.named("TRANSITION_B_OUTPUT_READY").isNotEmpty() }
        val b = need(s.deckB)
        s.ctl.pause()
        b.hasPcm = false
        s.ctl.resume()
        s.advance(0.20)
        assertEquals(1, s.named("TRANSITION_B_OUTPUT_READY").size)
        assertTrue(s.promoted.isEmpty())
        assertTrue(s.deckA.gain > 0.99)
        b.hasPcm = true
        s.advance(0.20)
        assertEquals(2, s.named("TRANSITION_B_OUTPUT_READY").size)
        s.until { s.promoted.isNotEmpty() }
    }

    @Test
    fun stallOfBIsNotedOncePerEpisode() {
        val s = Rig()
        s.toPreroll()
        s.until { s.bPlaying }
        s.advance(1.0)
        val b = need(s.deckB)
        assertTrue(s.named("DECK_STALL").isEmpty())
        // дек играет, но время файла стоит дольше окна наблюдения
        b.stallSec = 0.3
        s.advance(1.5)
        val stalls = s.named("DECK_STALL")
        assertEquals(1, stalls.size, "${s.events}")
        val f = fields(stalls[0].extra)
        assertEquals("B", f["deck"])
        assertTrue((f["ms"]?.toInt() ?: 0) >= 150)
        assertNotNull(f["rate"])
        assertEquals(s.events[0].id, stalls[0].id)
    }

    /** Плеер зовёт `consider` и после конца сведения (следующего трека уже нет), пока A ещё не отпущен: это не `FAILED`. */
    @Test
    fun considerAfterSettleBeforeReleaseOfADoesNotFailTransition() {
        val s = Rig()
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.PROMOTING }
        s.until { s.ctl.phase == BlendPhase.IDLE }
        assertFalse(s.released.any { it === s.deckA })
        s.nextRef = null
        s.deckA.pause()
        s.consider()
        s.advance(2.0, player = false)
        assertFalse(s.timeline.contains("TRANSITION_FAILED"), "${s.timeline}")
        assertEquals("TRANSITION_COMPLETED", s.timeline.last())
    }

    /** Дистанционное отключение посреди начатого перехода: доигрывает, следующий не начинается (как на ПК и iPhone). */
    @Test
    fun remoteDisableLetsStartedTransitionFinishAndBlocksNext() {
        val s = Rig()
        s.toPreroll()
        s.until { s.ctl.phase == BlendPhase.RUNNING }
        s.enabled = false
        s.remotelyOff = true
        s.until { s.promoted.isNotEmpty() }
        assertEquals(1, s.promoted.size)
        assertFalse(s.released.any { it === s.deckB })
        s.until { s.ctl.phase == BlendPhase.IDLE }
        val loads = s.loads
        s.nextRef = "c"
        s.advance(1.0)
        assertFalse(s.consider())
        assertEquals(loads, s.loads)
    }

    /**
     * B в фазе преролла уже слышен (бывает, когда план стартует B раньше такта 0): дистанционное отключение его не обрывает.
     * Состояние ставим вручную: у фикстур стенда B стартует ровно на границе фазы, окна «звучит, но ещё PREROLLING» нет.
     */
    @Test
    fun remoteDisableDoesNotCutAudibleBDuringPreroll() {
        val s = Rig()
        s.toPreroll()
        need(s.ctl.live).bPlaying = true
        assertEquals(BlendPhase.PREROLLING, s.ctl.phase)
        s.enabled = false
        s.remotelyOff = true
        assertTrue(s.consider())
        assertEquals(BlendPhase.PREROLLING, s.ctl.phase)
        assertTrue(s.released.isEmpty())
        assertTrue(s.consider(), "и на следующем тике тоже")
    }

    /** B ещё грузится (тихий): снимается тихо, план заново не строится. */
    @Test
    fun remoteDisableBeforeBStartsDropsPlanAndDoesNotRebuildIt() {
        val s = Rig(RigSetup(loadDelaySec = 5.0))
        s.toPreroll()
        s.enabled = false
        s.remotelyOff = true
        s.advance(step)
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        s.advance(2.0)
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
        assertFalse(s.consider())
    }

    /** Ручное выключение (не дистанционное) в фазе преролла по-прежнему снимает переход. */
    @Test
    fun manualDisableDuringPrerollStillDropsTransition() {
        val s = Rig(RigSetup(loadDelaySec = 5.0))
        s.toPreroll()
        s.enabled = false
        assertFalse(s.consider())
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
    }

    /** Ручное выключение, когда B уже слышен, тоже снимает переход: исключение действует только для дистанционного. */
    @Test
    fun manualDisableWithAudibleBStillDropsTransition() {
        val s = Rig()
        s.toPreroll()
        need(s.ctl.live).bPlaying = true
        s.enabled = false
        assertFalse(s.consider())
        assertEquals(BlendPhase.IDLE, s.ctl.phase)
    }
}
