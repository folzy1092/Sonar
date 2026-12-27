package com.folzy.sonar.core.blend

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

// Общие векторы windows/src/player/blend/groove.test.ts.
class BlendGrooveTest {
    private val starts = List(8) { 1000.0 + it * 2000.0 }
    private val four = 0x1111
    private val mask = listOf(1, 0, 0, 0, 0, 0x4440, four, 0)

    private fun signal(times: List<Int>, hz: Int): BlendFrames {
        val rate = BlendFeatures.SAMPLE_RATE
        val samples = FloatArray(rate * 18)
        for (at in times) {
            val base = BlendMath.jsRoundInt(at * rate / 1000.0)
            var i = 0
            while (i < 0.12 * rate) {
                samples[base + i] = (0.7 * exp(-i / (0.035 * rate)) * sin(2 * PI * hz * i / rate)).toFloat()
                i++
            }
        }
        return BlendFeatures.frames(samples)
    }

    private fun track(kicks: List<Int>): BlendAnalysis {
        val values = List(kicks.size) { 0.9 }
        return BlendFixtures.an("sc:1", -9.0).copy(bars = BlendBars(values, values, values, values, kicks))
    }

    @Test fun detectsLowAttacksButIgnoresHighClicksAndSilence() {
        val times = listOf(1000, 11750, 12250, 12750, 13000, 13500, 14000, 14500)
        assertEquals(mask, BlendStructure.barFeatures(signal(times, 75), starts, 2000.0).bars.kicks)
        val empty = starts.map { 0 }
        assertEquals(empty, BlendGroove.kickMasks(signal(times, 3800), starts, 2000.0))
        assertEquals(empty, BlendGroove.kickMasks(signal(emptyList(), 75), starts, 2000.0))
    }

    @Test fun equalPeaksKeepOnlyEarlierFrameAndRoundToClosestTick() {
        val f = signal(emptyList(), 75)
        for (i in 3..4) {
            f.fluxLow[i] = 1f
            f.low[i] = 1f
        }
        val start = BlendFeatures.frameTimeMs(3) - 15 * BlendFeatures.FRAME_MS
        assertEquals(listOf(0x8000, 0), BlendGroove.kickMasks(f, listOf(start, start + 16 * BlendFeatures.FRAME_MS),
            16 * BlendFeatures.FRAME_MS))
    }

    @Test fun ignoresIsolatedTicksAndMergesAdjacentBits() {
        assertEquals(listOf(86, 90, 94, 96, 100, 104, 108), BlendGroove.groove(mask + listOf(0, 1), 0, 10.0))
        assertEquals(listOf(96, 100, 104, 108), BlendGroove.groove(mask, 6, 8.0))
        assertEquals(emptyList(), BlendGroove.groove(listOf(1, 0, 0, 0x11, 0, 1), 0, 6.0))
        assertEquals(listOf(0, 4, 8), BlendGroove.groove(listOf(0x3333), 0, 0.75))
    }

    @Test fun holdsBassUntilTheSeriesIncludingThreeEighthsAndHalfOrDoubleTime() {
        val a = track(starts.map { four })
        val b = track(mask)
        assertEquals(5.375, BlendArrangement.bassTransfer(a, b, 0, 0, 8, 1.0))
        assertEquals(4.375, BlendArrangement.bassTransfer(a, b, 0, 1, 8, 1.0))
        assertEquals(2.1875, BlendArrangement.bassTransfer(a, b, 0, 1, 4, 2.0))
        assertEquals(2.75, BlendArrangement.bassTransfer(a, b, 0, 4, 4, 0.5))
        assertNull(BlendArrangement.bassTransfer(a, b.copy(gridStable = false), 0, 0, 8, 1.0))
    }

    @Test fun usesTheLastSustainedKickAndClosestIncomingAttack() {
        val a = track(listOf(four, four, four, 0x11, 0, 0, 0, 1))
        val b = track(starts.map { four })
        assertEquals(3.5, BlendGroove.guidedSwap(a.bars, b.bars, 0, 0, 8, 1.0))
        assertEquals(4.0, BlendGroove.guidedSwap(b.bars, b.bars, 0, 0, 8, 1.0))
        val isolated = track(listOf(1, 0, 0, 0, 1, 0, 0, 1))
        assertNull(BlendGroove.guidedSwap(b.bars, isolated.bars, 0, 0, 8, 1.0))
        val energetic = isolated.copy(bars = isolated.bars.copy(low = starts.indices.map { if (it < 5) 0.1 else 0.8 }))
        assertNull(BlendArrangement.bassTransfer(b, energetic, 0, 0, 8, 1.0))
        val old = b.copy(version = 1, bars = b.bars.copy(kicks = null))
        assertEquals(5.0, BlendArrangement.bassTransfer(old, energetic, 0, 0, 8, 1.0))
    }

    @Test fun noBassAndIncompleteMapAreDifferent() {
        val a = track(starts.map { four })
        val silent = track(starts.map { 0 })
        val b = silent.copy(bars = silent.bars.copy(low = starts.map { 0.05 }))
        assertEquals(7.75, BlendArrangement.bassTransfer(a, b, 0, 0, 8, 1.0))
        assertNull(BlendArrangement.bassTransfer(a, b, 0, 1, 8, 1.0))
    }

    @Test fun guidedBassIsOnlyForAutomaticSyncedTransition() {
        fun map(ref: String): BlendAnalysis {
            val a = BlendFixtures.track(ref, energy = 0.85)
            return a.copy(version = 2, bars = a.bars.copy(kicks = a.bars.low.map { four }))
        }
        val a = map("a")
        val b = map("b")
        val opts = BlendFixtures.opts.copy(lengthSec = 22.0, cutSec = 0.0, timing = BlendTiming.Auto)
        val automatic = BlendPlanner.plan(a, b, opts).first { it.kind == BlendKind.BASS }
        assertEquals(automatic.bars / 2.0, automatic.bassSwapBar)
        val curves = BlendMix.curvesFor(automatic, BlendFixtures.NYQUIST)
        val left = curves.a.getValue(DeckParam.LOW)
        val right = curves.b.getValue(DeckParam.LOW)
        assertEquals(left[1].bar, right[0].bar, 1e-10)
        assertEquals(automatic.bars / 2.0, right[1].bar, 1e-10)
        assertEquals(0.0, right[1].v)
        assertNull(BlendPlanner.plan(a, b, opts.copy(type = BlendType.BASS)).first().bassSwapBar)
    }
}
