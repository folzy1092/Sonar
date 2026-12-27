package com.folzy.sonar.core.blend

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Зеркало windows/src/player/blend/planner.test.ts. Здесь же проверяем огибающие реального дека.
class BlendArrangementTest {
    @Test
    fun firstUnfinishedSpanIncludesOverlappingLinesAndExcludesExactEnd() {
        val spans = listOf(1 to 5, 4 to 10, 6 to 7, 8 to 9, 12 to 50, 15 to 25, 40 to 60, 60 to 61).map { (a, b) ->
            BlendVocalTiming.Span(a.toDouble(), b.toDouble(), BlendVocalTiming.Role.MAIN)
        }
        val index = BlendArrangement.SpanIndex(spans)
        for (step in 0..130) {
            val ms = step * 0.5
            val first = spans.indexOfFirst { it.endMs > ms }
            assertEquals(if (first < 0) spans.size else first, index.first(ms))
        }
        assertEquals(0, BlendArrangement.SpanIndex(emptyList()).first(1.0))
    }

    private val opts = BlendFixtures.opts.copy(timing = BlendTiming.Auto, lengthSec = 10.0)

    private fun dense(ref: String, bpm: Double): BlendAnalysis {
        val a = BlendFixtures.track(ref, bpm, energy = 0.85)
        return a.copy(bars = a.bars.copy(low = a.bars.energy, onsets = a.bars.energy))
    }

    @Test
    fun acousticRegionsCannotSetWordBoundaries() {
        val original = BlendFixtures.track("v", bpm = 120.0, nBars = 8)
        val sample = original.copy(startMs = 130.0, bars = original.bars.copy(
            mid = listOf(0.9, 0.9, 0.3, 0.94, 0.1, 0.8, 0.8, 0.9),
            low = listOf(0.1, 0.1, 0.1, 0.1, 0.1, 0.2, 0.2, 0.89),
            onsets = List(8) { 0.4 },
        ))
        assertTrue(BlendArrangement.acousticSpans(sample).isEmpty())
        val track = sample.copy(version = 2)
        val pair = BlendPair(track, track, opts)
        assertEquals(listOf(130.0, 10_000.0), pair.voice.a.map { it.startMs })
        assertEquals(listOf(4_000.0, 14_000.0), pair.voice.b.map { it.endMs })
        assertEquals(0.16, pair.voiceWeight, 1e-8)
        assertTrue(pair.firstWord == null)
        assertEquals(0.0, pair.lastWordEnd)
        assertFalse(pair.vocalPickup)
    }

    @Test
    fun dense100To71AvoidsDoubleDrumsWithoutTouchingManualFilterOrQuietIntro() {
        val a = dense("a", 100.0)
        val b = dense("b", 71.0)
        val best = BlendPlanner.plan(a, b, opts).first()
        assertEquals(BlendKind.FILTER, best.kind)
        assertFalse(best.sync)
        assertEquals(best.bars - 1, best.inAtBar)
        val curves = BlendMix.curvesFor(best, 24_000.0)
        val cue = best.inAtBar.toDouble()
        assertEquals(best.inMs + 600.0, BlendTimeline.expectedB(best, b, cue + 0.25), 1e-8)
        val accelerated = best.copy(tempoB = 71 * 1.1)
        assertEquals(best.inMs + 660.0, BlendTimeline.expectedB(accelerated, b, cue + 0.25), 1e-8)
        assertEquals(150.0, BlendTimeline.deckValue(curves, BlendSide.A, DeckParam.HP_HZ, cue), 1e-8)
        assertEquals(-16.0, BlendTimeline.deckValue(curves, BlendSide.A, DeckParam.LOW, cue), 1e-8)
        assertEquals(1.0, BlendTimeline.deckValue(curves, BlendSide.B, DeckParam.GAIN, cue + 0.045 * best.tempoA / 240), 1e-8)
        assertEquals(0.18, BlendTimeline.deckValue(curves, BlendSide.A, DeckParam.GAIN, cue + 0.25), 1e-8)
        assertEquals(0.0, BlendTimeline.deckValue(curves, BlendSide.B, DeckParam.GAIN, cue))
        assertEquals(1.0, BlendTimeline.deckValue(curves, BlendSide.B, DeckParam.GAIN, cue + 0.25))
        assertEquals(0, BlendPlanner.plan(a, b, opts.copy(type = BlendType.FILTER)).first().inAtBar)
        val quiet = b.copy(bars = b.bars.copy(low = List(b.bars.low.size) { 0.05 }))
        assertTrue(BlendPlanner.plan(a, quiet, opts).all { it.kind != BlendKind.FILTER || it.inAtBar == 0 })
    }

    @Test
    fun firstWordOfBIsPreservedWithRateChangeAndWhenLateButWeakEvidenceUsesMid() {
        val a = BlendFixtures.track("a")
        val b = BlendFixtures.track("b")
        fun voice(start: Double, end: Double) = BlendVocalTiming(
            0.9, listOf(BlendVocalTiming.Span(start, end, BlendVocalTiming.Role.MAIN)),
        )
        val vocalsB = voice(100.0, 2_600.0)
        val options = opts.copy(vocalsA = voice(90_000.0, a.endMs), vocalsB = vocalsB, rateB = 0.98)
        val plans = BlendPlanner.plan(a, b, options)
        assertTrue(plans.isNotEmpty() && plans.all { it.inMs <= 100 })
        val late = BlendPlanner.plan(a, b, options.copy(timing = BlendTiming.CutLimit))
        assertTrue(late.isNotEmpty() && late.all { it.inMs <= 100 })
        assertTrue(plans.any { it.parts.getValue(ScorePart.VOCAL) < 1 })
        for (start in listOf(0.0, 369.0, 370.0, 371.0)) {
            val early = BlendPlanner.plan(a, b.copy(firstBeatMs = 370.0),
                options.copy(vocalsB = voice(start, 2400.0), cutSec = 0.0)).first()
            assertTrue(early.vocalPickup == true)
            val curves = BlendMix.curvesFor(early, 24000.0)
            val cue = early.inAtBar.toDouble()
            assertEquals(0.18, BlendTimeline.deckValue(curves, BlendSide.A, DeckParam.GAIN, cue), 1e-8)
            assertEquals(0.0, BlendTimeline.deckValue(curves, BlendSide.A, DeckParam.GAIN, cue + 0.25))
            assertEquals(1.0, BlendTimeline.deckValue(curves, BlendSide.B, DeckParam.GAIN, cue + 0.015 * early.tempoA / 240.0))
        }
        val denseB = dense("b", 100.0)
        val unmarked = denseB.copy(version = 2, firstBeatMs = 370.0, downbeat = 1,
            bars = denseB.bars.copy(mid = denseB.bars.mid.map { 0.93 }))
        val intro = BlendPlanner.plan(dense("a", 100.0), unmarked, opts)
        assertTrue(intro.isNotEmpty() && intro.all { it.inMs == 0.0 && it.vocalPickup == true && !it.sync })
        val quiet = unmarked.copy(bars = unmarked.bars.copy(mid = unmarked.bars.mid.map { 0.05 }))
        assertTrue(BlendPlanner.plan(dense("a", 100.0), quiet, opts).none { it.vocalPickup == true })
        val pickup = b.copy(firstBeatMs = 370.0, downbeat = 1)
        for (cut in listOf(0.0, 8.0)) {
            val early = BlendPlanner.plan(a, pickup, options.copy(cutSec = cut))
            assertTrue(early.isNotEmpty() && early.all {
                it.inMs == 0.0 && !it.sync && it.kind == BlendKind.FILTER && it.inAtBar == it.bars - 1
            })
        }
        assertEquals(
            BlendPlanner.plan(a, b, options.copy(vocalsB = null)),
            BlendPlanner.plan(a, b, options.copy(vocalsB = vocalsB.copy(confidence = 0.2))),
        )
    }

    @Test
    fun bothEnvelopesCueTempoAndBackingVocalContributeToAudibleConflict() {
        val plan = BlendFixtures.planOf(BlendKind.FILTER).copy(inAtBar = 7, inMs = 1000.0, tempoB = 124.0, sync = true)
        val a = BlendVocalTiming.Span(plan.outMs + 7 * 1875, plan.outMs + 8 * 1875, BlendVocalTiming.Role.MAIN)
        val b = BlendVocalTiming.Span(1000.0, 2800.0, BlendVocalTiming.Role.MAIN)
        fun overlap(cue: BlendVocalTiming.Span, held: Boolean = true, gain: Double = 0.0) =
            BlendArrangement.vocalOverlap(
                plan.copy(gainDb = gain), BlendArrangement.VoiceContext(listOf(a), listOf(cue)), 1875.0, 240000.0 / 124, held,
            )
        val main = overlap(b)
        assertTrue(main > 0)
        assertEquals(0.0, overlap(b.copy(startMs = 300.0, endMs = 990.0)))
        assertEquals(main / 4, overlap(b.copy(role = BlendVocalTiming.Role.ADLIB)), 1e-9)
        assertTrue(overlap(b, gain = 6.0) < main)
        assertTrue(overlap(b, held = false) > main)
    }

    @Test
    fun bassOf128To126StaysWithAUntilTheNinthBarOfB() {
        val a = dense("a", 128.0)
        val b = dense("b", 126.0).let { b ->
            b.copy(bars = b.bars.copy(low = b.bars.low.mapIndexed { i, v -> if (i < 8) 0.04 else v }))
        }
        val plan = BlendPlanner.plan(a, b, opts.copy(lengthSec = 22.0, cutSec = 0.0)).first { it.kind == BlendKind.BASS }
        assertEquals(12, plan.bars)
        assertEquals(8.0, plan.bassSwapBar)
        val curves = BlendMix.curvesFor(plan, 24_000.0)
        assertEquals(0.0, BlendTimeline.deckValue(curves, BlendSide.A, DeckParam.LOW, 7.5))
        assertTrue(BlendTimeline.deckValue(curves, BlendSide.B, DeckParam.LOW, 7.5) < -20.0)
        assertEquals(0.0, BlendTimeline.deckValue(curves, BlendSide.B, DeckParam.LOW, 8.1))
        assertEquals(-40.0, BlendTimeline.deckValue(curves, BlendSide.A, DeckParam.LOW, 8.1))
    }
}
