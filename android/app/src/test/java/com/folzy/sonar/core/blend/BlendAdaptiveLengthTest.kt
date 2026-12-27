package com.folzy.sonar.core.blend

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class BlendAdaptiveLengthTest {
    private val opts = BlendFixtures.opts.copy(timing = BlendTiming.Auto, cutSec = 0.0, lengthSec = 16.0)

    private fun track(ref: String, energy: Double = 0.2, bpm: Double = 120.0, tailMs: Double = 2000.0): BlendAnalysis {
        val a = BlendFixtures.track(ref, bpm = bpm, energy = energy, tailMs = tailMs)
        val xs = a.bars.energy
        return a.copy(version = 2, bars = BlendBars(xs, xs, xs, xs, xs.map { 0x1111 }))
    }

    private fun voice(start: Double, end: Double) =
        BlendVocalTiming(0.95, listOf(BlendVocalTiming.Span(start, end, BlendVocalTiming.Role.MAIN)))

    @Test fun comparesFiveLengthsAndAlignsFullPhrases() {
        val a = track("a")
        val b = track("b")
        val choices = BlendPlanner.plan(a, b, opts)
        val first = choices.first()
        assertEquals(16, first.bars)
        assertEquals(BlendKind.SMOOTH, first.kind)
        assertEquals(96000.0, first.outMs)
        assertEquals(0.0, first.inMs)
        assertTrue(choices.map { it.bars }.containsAll(listOf(1, 2, 4, 8, 16)))
        assertEquals(choices, BlendPlanner.plan(a, b, opts))
        for (plan in choices) {
            val curves = BlendMix.curvesFor(plan, 24000.0)
            for (deck in listOf(curves.a, curves.b)) for (keys in deck.values) assertTrue(keys.all { it.bar >= 0 })
        }
    }

    @Test fun denseVoicesShortenTheOverlapWhileManualTimingAndKindWin() {
        val a = track("a", 0.9)
        val b = track("b", 0.9)
        val dense = opts.copy(lengthSec = 10.0, vocalsA = voice(90000.0, 128000.0), vocalsB = voice(0.0, 25000.0))
        val best = BlendPlanner.plan(a, b, dense).first()
        assertTrue(BlendMix.curvesFor(best, 24000.0).promoteBar - best.inAtBar <= 2)
        val exact = dense.copy(timing = BlendTiming.StartBefore(16.0))
        fun legacy(t: BlendAnalysis) = t.copy(version = 1, bars = t.bars.copy(kicks = null))
        assertEquals(BlendPlanner.plan(legacy(a), legacy(b), exact), BlendPlanner.plan(a, b, exact))
        val smooth = BlendPlanner.plan(a, b, dense.copy(type = BlendType.SMOOTH)).first()
        assertEquals(BlendPlanner.shapeOf(BlendKind.SMOOTH, BlendPlanner.lengthBars(10.0, 120.0)).bars, smooth.bars)
    }

    @Test fun checksRemainingFileTimeOnBAtItsEffectiveRate() {
        val a = track("a")
        val b = track("b").copy(durationMs = 3700.0, endMs = 3700.0)
        val choices = BlendPlanner.plan(a, b, opts.copy(rateB = 1.25))
        assertTrue(choices.isNotEmpty())
        for (plan in choices) {
            val end = BlendMix.curvesFor(plan, 24000.0).endBar
            val used = (end - plan.inAtBar) * 2000 * (if (plan.sync) plan.beatRatio else 1.25)
            assertTrue(plan.inMs + used <= b.durationMs - BlendPlanner.END_SAFE_MS)
        }
        assertTrue(BlendPlanner.plan(a, b.copy(durationMs = 900.0, endMs = 900.0), opts).isEmpty())
    }

    @Test fun rewardsBothPhraseBoundariesForShortAndLongIntros() {
        for (intro in listOf(1, 4, 8)) {
            val a = track("a").copy(phrases = listOf(BlendPhrase(0, PhraseKind.BODY), BlendPhrase(64 - intro, PhraseKind.OUTRO)))
            val b = track("b").copy(phrases = listOf(BlendPhrase(0, PhraseKind.INTRO), BlendPhrase(intro, PhraseKind.BODY)))
            val choices = BlendPlanner.plan(a, b, opts.copy(lengthSec = 10.0))
            val matched = choices.first { it.inAtBar == 0 && it.bars == intro }
            assertTrue(matched.parts.getValue(ScorePart.PHRASES) >= 0.95)
            assertEquals(matched, choices.first())
            assertTrue(matched.sync)
            assertEquals((64 - intro) * 2000.0, matched.outMs)
            assertEquals(0.0, matched.inMs)
            assertTrue(matched.score > choices.first { it.kind == matched.kind && it.bars != intro }.score)
        }
    }

    @Test fun repeatedLateFilterAppearsOnceWithShortestLead() {
        val a = track("a", 0.9, 100.0, 500.0)
        val b = track("b", 0.9, 71.0)
        val dense = opts.copy(lengthSec = 10.0, vocalsA = voice(a.endMs - 20000.0, a.endMs), vocalsB = voice(0.0, 24000.0))
        val filter = BlendPlanner.plan(a, b, dense).single { it.kind == BlendKind.FILTER }
        assertEquals(2, filter.bars)
        assertEquals(1, filter.inAtBar)
        assertEquals(148800.0, filter.outMs)
        assertEquals(153600.0, filter.endAMs)
        assertEquals(0.0, filter.inMs)
        assertEquals(true, filter.vocalPickup)
        assertEquals(0.7419, filter.score, 1e-5)
        assertEquals(4, BlendPlanner.plan(a, b, dense.copy(type = BlendType.FILTER)).first().bars)
    }
}
