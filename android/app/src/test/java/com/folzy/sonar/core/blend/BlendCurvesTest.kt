package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Кривые сведения (docs/BLEND.md §8, §14) — порт `ios/SonarTests/BlendCurvesTests.swift`
// ↔ `windows/src/player/blend/curves.test.ts`; менять во всех местах: в начале B молчит, в конце A молчит; после
// свапа ровно один бас; равная мощность без провалов > 1.5 дБ; B на полной за долю у «Эха» и «На дроп»; резкие места
// ≥ 5 мс. Плюс чистая часть `automation.ts` и `startBar` / `expectedB`.

class BlendCurvesTest {
    private val f = BlendFixtures
    private val minStepSec = 0.005
    private val eps = 1e-9

    private fun curves(plan: TransitionPlan): BlendCurves = BlendMix.curvesFor(plan, f.NYQUIST)

    private fun same(expected: Double, actual: Double, tol: Double = 0.0, msg: String? = null) =
        assertEquals(expected, actual, tol, msg)

    @Test
    fun bSilentAtStartASilentAtEndBFull() {
        for (kind in BlendKind.entries) {
            val c = curves(f.planOf(kind))
            same(0.0, BlendMix.paramsAt(c, 0.0).second.gain, msg = "$kind")
            same(1.0, BlendMix.paramsAt(c, 0.0).first.gain, msg = "$kind")
            val end = BlendMix.paramsAt(c, c.endBar)
            same(0.0, end.first.gain, msg = "$kind")
            same(1.0, end.second.gain, 0.5e-9, "$kind")
            // после «промоута» A не звучит сухим ни на такте
            assertTrue(BlendMix.paramsAt(c, c.promoteBar + 0.01).first.gain < eps, "$kind")
        }
    }

    @Test
    fun bSilentBeforeItsEntry() {
        for (kind in BlendKind.entries) {
            val plan = f.planOf(kind)
            val c = curves(plan)
            for (bar in f.sample(plan.inAtBar.toDouble())) {
                same(0.0, BlendMix.paramsAt(c, bar).second.gain, msg = "$kind @$bar")
            }
        }
    }

    @Test
    fun bassSwapAlwaysExactlyOneBass() {
        for (bars in listOf(4, 8, 16)) {
            val c = curves(f.planOf(BlendKind.BASS) { it.copy(bars = bars) })
            val swap = bars.toDouble() / 2
            for (bar in f.sample(c.endBar)) {
                if (abs(bar - swap) < 0.01) continue // внутри 8-миллисекундного свапа
                val (a, b) = BlendMix.paramsAt(c, bar)
                assertEquals(1, listOf(a.low, b.low).count { it == 0.0 })
                assertEquals(1, listOf(a.low, b.low).count { it == BlendChain.ISO_MIN_DB })
                assertEquals(bar < swap, a.low == 0.0)
            }
        }
    }

    @Test
    fun equalPowerNoDipOverOneAndHalfDb() {
        for (kind in listOf(BlendKind.BASS, BlendKind.FILTER, BlendKind.SMOOTH)) {
            val c = curves(f.planOf(kind))
            for (bar in f.sample(c.endBar)) {
                val (a, b) = BlendMix.paramsAt(c, bar)
                assertTrue(10 * log10(a.gain * a.gain + b.gain * b.gain) >= -1.5, "$kind @$bar")
            }
        }
    }

    @Test
    fun bassBMidsOnlyBeforeSwapAHoldsThenFades() {
        val c = curves(f.planOf(BlendKind.BASS))
        // 8 тактов: свап на 4, «такт» = 1, A гаснет с 6
        same(BlendChain.ISO_MIN_DB, BlendMix.paramsAt(c, 1.0).second.high)
        same(BlendChain.ISO_MIN_DB, BlendMix.paramsAt(c, 1.0).second.low)
        same(0.8, BlendMix.paramsAt(c, 3.9).second.gain, 0.5e-9)
        same(1.0, BlendMix.paramsAt(c, 5.0).second.gain)
        same(0.0, BlendMix.paramsAt(c, 5.0).second.high)
        same(-20.0, BlendMix.paramsAt(c, 5.0).first.high)
        same(0.8, BlendMix.paramsAt(c, 6.0).first.gain, 0.5e-9)
        same(BlendChain.ISO_MIN_DB, BlendMix.paramsAt(c, 6.0).first.high)
        same(0.0, BlendMix.paramsAt(c, 8.0).first.gain)
    }

    @Test
    fun dropBFullRightOnDrop() {
        val plan = f.planOf(BlendKind.DROP)
        val c = curves(plan)
        same(1.0, BlendMix.paramsAt(c, plan.inAtBar.toDouble() + 0.25).second.gain, 0.5e-9)
    }

    @Test
    fun dropRiserEchoRingsOverDrop() {
        val plan = f.planOf(BlendKind.DROP)
        val c = curves(plan)
        val n = plan.bars.toDouble()
        same(0.0, BlendMix.paramsAt(c, n - 1).first.echoSend)
        same(1.0, BlendMix.paramsAt(c, n - 0.25).first.echoSend)
        assertTrue(BlendMix.paramsAt(c, n + 1).first.feedback > 0)
        same(0.0, BlendMix.paramsAt(c, n + 1).first.gain)
        same(n + 2, c.endBar)
        same(0.0, BlendMix.paramsAt(c, c.endBar).first.echoSend)
    }

    @Test
    fun echoBFadesInOverBarBassOverTwo() {
        val plan = f.planOf(BlendKind.ECHO)
        val c = curves(plan)
        val one = plan.inAtBar.toDouble()
        assertTrue(BlendMix.paramsAt(c, one + 0.25).second.gain > 0)
        assertTrue(BlendMix.paramsAt(c, one + 0.25).second.gain < 1)
        same(1.0, BlendMix.paramsAt(c, one + 1).second.gain, 0.5e-9)
        assertTrue(BlendMix.paramsAt(c, one + 1).second.low < 0)
        same(0.0, BlendMix.paramsAt(c, one + 2).second.low)
    }

    @Test
    fun everyChangeAtLeastFiveMsEvenWhenTempoRises() {
        for (kind in BlendKind.entries) {
            val plan = f.planOf(kind) { it.copy(tempoB = 135.0) }
            val c = curves(plan)
            val fastest = max(plan.tempoA, plan.tempoB)
            for (s in BlendMix.steps(c)) {
                assertTrue((s.bars * 240) / fastest >= minStepSec - eps, "$kind ${s.side} ${s.param}")
            }
        }
    }

    @Test
    fun filterHighpassLowpassAndBassHandoff() {
        val c = curves(f.planOf(BlendKind.FILTER))
        same(20.0, BlendMix.paramsAt(c, 0.0).first.hpHz)
        same(1200.0, BlendMix.paramsAt(c, 8.0).first.hpHz, 0.5e-6)
        same(f.NYQUIST, BlendMix.paramsAt(c, 8.0).second.lpHz, 0.5e-6)
        for (bar in f.sample(8.0)) {
            val (a, b) = BlendMix.paramsAt(c, bar)
            if (a.hpHz < 150) same(-12.0, b.low, msg = "@$bar")
        }
    }

    @Test
    fun echoDivisionUsesTempoAndLeadTime() {
        same(0.0, BlendMix.echoInterval(0.0, 1))
        same(0.0, BlendMix.echoInterval(120.0, 0))
        same(1.0 / 3, BlendMix.echoInterval(90.0, 1))
        same(0.375, BlendMix.echoInterval(120.0, 1))
        same(0.5, BlendMix.echoInterval(120.0, 2))
        same(60.0 / 174, BlendMix.echoInterval(174.0, 1))
    }

    @Test
    fun echoBuildsUpDryAFadesHalfBarAfterOne() {
        val c = curves(f.planOf(BlendKind.ECHO))
        same(0.0, BlendMix.paramsAt(c, 0.0).first.echoSend)
        val half = BlendMix.paramsAt(c, 0.375).first.echoSend
        assertTrue(half > 0)
        assertTrue(half < 1)
        same(1.0, BlendMix.paramsAt(c, 0.75).first.echoSend)
        same(0.55, BlendMix.paramsAt(c, 0.75).first.feedback, 0.5e-9)
        same(1.0, BlendMix.paramsAt(c, 1.0).first.gain)
        // не обрыв: через четверть такта после «раз» сухой A ещё слышен
        assertTrue(BlendMix.paramsAt(c, 1.25).first.gain > 0.5)
        same(0.0, BlendMix.paramsAt(c, 1.5).first.gain)
        same(0.3, BlendMix.paramsAt(c, 3.0).first.feedback, 0.5e-9)
        same((0.75 * 60) / 128, c.echoDelaySec, 0.5e-9)
        // A отпускают только когда он замолк
        same(1.5, c.promoteBar)
        same(3.0, c.endBar)
    }

    @Test
    fun afterLastKeyRestOrLastValue() {
        val c = curves(f.planOf(BlendKind.SMOOTH))
        val after = BlendMix.paramsAt(c, 100.0)
        assertTrue(after.second.same(c.rest.with(DeckParam.GAIN, after.second.gain)))
        same(c.rest.hpHz, after.first.hpHz)
        same(f.NYQUIST, after.first.lpHz)
    }

    @Test
    fun keyBarsInWindowAndSorted() {
        val c = curves(f.planOf(BlendKind.BASS))
        val bars = BlendMix.keyBars(c, 1.0, 5.0)
        assertTrue(bars.isNotEmpty())
        for (i in bars.indices) {
            assertTrue(bars[i] > 1)
            assertTrue(bars[i] <= 5)
            if (i > 0) assertTrue(bars[i] > bars[i - 1])
        }
    }

    // MARK: - tempoAt

    @Test
    fun tempoWithoutSyncIsNull() {
        assertNull(BlendMix.tempoAt(f.planOf(BlendKind.ECHO), 1.0))
    }

    @Test
    fun tempoSmoothstepFromAToB() {
        val plan = f.planOf(BlendKind.BASS) { it.copy(tempoA = 124.0, tempoB = 126.0) }
        fun at(bar: Double): Double = assertNotNull(BlendMix.tempoAt(plan, bar))
        same(124.0, at(0.0))
        same(126.0, at(8.0))
        same(125.0, at(4.0), 0.5e-9)
        same(126.0, at(20.0))
        var prev = 0.0
        for (bar in f.sample(8.0)) {
            val t = at(bar)
            assertTrue(t >= prev)
            prev = t
        }
    }

    @Test
    fun tempoHalfGridGoesToDoubledB() {
        val plan = f.planOf(BlendKind.BASS) { it.copy(tempoA = 128.0, tempoB = 64.0, beatRatio = 0.5) }
        same(128.0, assertNotNull(BlendMix.tempoAt(plan, 8.0)))
    }

    // MARK: - automation.ts и контроллер

    @Test
    fun deckValueRestBeforeStartAndGainMulOnB() {
        val c = curves(f.planOf(BlendKind.BASS))
        same(c.rest.gain, BlendTimeline.deckValue(c, BlendSide.A, DeckParam.GAIN, -1.0))
        same(c.rest.high, BlendTimeline.deckValue(c, BlendSide.A, DeckParam.HIGH, -0.5))
        // к концу перехода поправка ушла: B на своей громкости, без скачка после перехода
        same(1.0, BlendTimeline.deckValue(c, BlendSide.B, DeckParam.GAIN, c.endBar, 2.0), 1e-9)
        same(1.0, BlendTimeline.deckValue(c, BlendSide.A, DeckParam.GAIN, 0.0, 2.0))
        val values = BlendTimeline.deckValues(c, BlendSide.B, c.endBar, 0.5)
        same(1.0, values.gain, 1e-9)
        same(c.rest.hpHz, values.hpHz)
    }

    /** Баг «на переходе громко, потом резко тише»: поправка громкости только убавляет и к концу уходит в 1. */
    @Test
    fun gainTimelineNeverBoostsAndEndsAtRest() {
        val muls = listOf(10.0.pow(6.0 / 20), 10.0.pow(-6.0 / 20))
        for (kind in BlendKind.entries) {
            val c = curves(f.planOf(kind))
            for (mul in muls) {
                for (bar in f.sample(c.endBar)) {
                    assertTrue(BlendTimeline.deckValue(c, BlendSide.A, DeckParam.GAIN, bar, mul) <= 1 + 1e-9)
                    assertTrue(BlendTimeline.deckValue(c, BlendSide.B, DeckParam.GAIN, bar, mul) <= 1 + 1e-9)
                }
                same(c.rest.gain, BlendTimeline.deckValue(c, BlendSide.B, DeckParam.GAIN, c.endBar, mul), 1e-9)
            }
        }
        val c = curves(f.planOf(BlendKind.SMOOTH))
        same(-6.0, 20 * log10(BlendTimeline.trim(c, BlendSide.B, 0.0, 10.0.pow(-6.0 / 20))), 1e-6)
        same(1.0, BlendTimeline.trim(c, BlendSide.B, 0.0, 10.0.pow(6.0 / 20)))
        same(-6.0, 20 * log10(BlendTimeline.trim(c, BlendSide.A, c.endBar, 10.0.pow(6.0 / 20))), 1e-6)
    }

    @Test
    fun curvedParamsOnlyWithCurves() {
        val c = curves(f.planOf(BlendKind.BASS))
        assertEquals(listOf(DeckParam.GAIN, DeckParam.LOW, DeckParam.HIGH), BlendTimeline.curvedParams(c, BlendSide.A))
        assertEquals(listOf(DeckParam.GAIN, DeckParam.LOW, DeckParam.HIGH), BlendTimeline.curvedParams(c, BlendSide.B))
    }

    @Test
    fun spanBarsSamplesAndKeyBarsInOrder() {
        val c = curves(f.planOf(BlendKind.BASS))
        val span = BlendSpan(bar = 1.5, t0 = 0.0, secPerBar = 1.875, horizonSec = 1.875)
        val bars = BlendTimeline.spanBars(c, span)
        val to = span.bar + span.horizonSec / span.secPerBar
        assertTrue(bars.contains(2.0)) // ключевой такт громкости B
        same(to, bars.lastOrNull() ?: -1.0)
        assertTrue((bars.firstOrNull() ?: -1.0) > span.bar)
        for (i in 1 until bars.size) {
            assertTrue(bars[i] > bars[i - 1])
            assertTrue(bars[i] - bars[i - 1] <= BlendTimeline.SAMPLE_SEC / span.secPerBar + eps)
        }
    }

    @Test
    fun startBarLeadsTwoBarsButNotBeforeFileStart() {
        val anB = f.track("ym:b", bpm = 128.0)
        same(0.0, BlendTimeline.startBar(f.planOf(BlendKind.BASS), anB))
        same(-2.0, BlendTimeline.startBar(f.planOf(BlendKind.BASS) { it.copy(inMs = 10_000.0) }, anB))
        same(-1.0, BlendTimeline.startBar(f.planOf(BlendKind.BASS) { it.copy(inMs = 1875.0) }, anB), 1e-12)
        same(1.0, BlendTimeline.startBar(f.planOf(BlendKind.ECHO) { it.copy(inMs = 10_000.0) }, anB))
    }

    @Test
    fun expectedBFollowsBGrid() {
        val plan = f.planOf(BlendKind.BASS) { it.copy(inMs = 10_000.0) }
        same(13_750.0, BlendTimeline.expectedB(plan, f.track("ym:b", bpm = 128.0), 2.0), 1e-9)
        val half = f.planOf(BlendKind.BASS) { it.copy(inMs = 10_000.0, beatRatio = 0.5) }
        same(13_750.0, BlendTimeline.expectedB(half, f.track("ym:b", bpm = 64.0), 2.0), 1e-9)
        same(6_250.0, BlendTimeline.expectedB(plan, f.track("ym:b", bpm = 128.0), -2.0), 1e-9)
    }
}
