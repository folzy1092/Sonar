package com.folzy.sonar.core.blend

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Общие с Windows local-key.test.ts и planner.test.ts распределения энергии, без аудиозаписей. */
class BlendLocalKeyTest {
    @Test fun oneAudibleBarOfTheFilterCannotConfirmAKeyShift() {
        fun dense(ref: String, bpm: Double, key: Int): BlendAnalysis {
            val t = BlendFixtures.track(ref, bpm = bpm, key = key, energy = 0.9)
            val values = t.bars.energy
            return t.copy(version = 2, bars = t.bars.copy(
                low = values, onsets = values, kicks = values.map { 0x1111 },
                localKey = values.map { key }, localKeyConf = values.map { 70 },
            ))
        }
        val opts = BlendFixtures.opts.copy(lengthSec = 10.0, cutSec = 0.0, timing = BlendTiming.Auto)
        val plan = BlendPlanner.plan(dense("a", 100.0, 0), dense("b", 71.0, 1), opts).first()
        assertEquals(BlendKind.FILTER, plan.kind)
        assertEquals(1, plan.bars - plan.inAtBar)
        assertEquals(0.0, plan.shift)
    }

    @Test fun tonalChangeAtTheEndAndUnknownTail() {
        val c = floatArrayOf(5f, 2f, 3.5f, 2f, 4.5f, 4f, 2f, 4.5f, 2f, 3.5f, 1.5f, 4f)
        val d = FloatArray(12) { c[(it + 10) % 12] }
        val all = List(50) { c } + List(8) { d } + List(6) { FloatArray(12) }
        val sums = DoubleArray(12) { 50.0 * c[it] + 8.0 * d[it] }
        assertEquals(0, BlendKey.keyOfChroma(sums).key)
        val tonal = BlendLocalKey.tonalWindows(all)
        assertEquals(all.size, tonal.keys.size)
        assertEquals(0, tonal.keys[15])
        assertEquals(2, tonal.keys[54])
        assertTrue(tonal.confidence[54] >= 15)
        assertEquals(-1, tonal.keys.last())
        assertEquals(0, tonal.confidence.last())
    }

    @Test fun atLeastTwoConfirmedBarsAndTwoThirdsOfTheWindowMustAgree() {
        val bars = keyed("a", 0, local = { if (it in 2..3) -1 else 0 }, confidence = 15).bars
        assertNull(BlendLocalKey.overlapKey(bars, 0, 1))
        assertEquals(0, BlendLocalKey.overlapKey(bars, 0, 3))
        assertNull(BlendLocalKey.overlapKey(bars, 0, 4))
        assertEquals(0, BlendLocalKey.overlapKey(bars, 0, 6))
        assertNull(BlendLocalKey.overlapKey(bars, 63, 3))
    }

    private fun keyed(ref: String, key: Int, local: (Int) -> Int = { key }, confidence: Int = 68): BlendAnalysis {
        val a = BlendFixtures.track(ref, key = key)
        val n = a.bars.energy.size
        return a.copy(version = 2, bars = a.bars.copy(
            kicks = List(n) { 0x1111 }, localKey = List(n, local), localKeyConf = List(n) { confidence },
        ))
    }

    private fun bass(a: BlendAnalysis, b: BlendAnalysis) =
        BlendPlanner.plan(a, b, BlendFixtures.opts.copy(type = BlendType.BASS, cutSec = 0.0)).first()

    @Test fun localKeyOfTheEndingOverridesTheGlobalKey() {
        val a = keyed("a", 0)
        val b = keyed("b", 1)
        assertEquals(-1.0, bass(a, b).shift)
        val changed = keyed("a", 0, local = { if (it >= 52) 1 else 0 })
        val plan = bass(changed, b)
        assertEquals(0.0, plan.shift)
        assertEquals(1.0, assertNotNull(plan.parts[ScorePart.KEY]))
    }

    @Test fun noTranspositionWithWeakConflictingOrInsufficientLocalEvidence() {
        val a = keyed("a", 0)
        for (b in listOf(
            keyed("b", 1, confidence = 6),
            keyed("b", 1, local = { if (it < 16) 2 else 1 }),
            keyed("b", 1, local = { if (it % 2 == 0) 3 else 1 }),
            keyed("b", 1, local = { if (it == 0) 1 else -1 }),
            BlendFixtures.track("b", key = 1),
        )) assertEquals(0.0, bass(a, b).shift)
        assertEquals(-1.0, bass(BlendFixtures.track("a", key = 0), BlendFixtures.track("b", key = 1)).shift)
    }

    @Test fun profileFieldsMustBePresentTogetherAndMatchTheNumberOfBars() {
        val a = keyed("a", 0)
        val bars = a.bars
        assertEquals(a, BlendAnalysis.fromJson(a.toJson()))
        val old = a.copy(bars = bars.copy(localKey = null, localKeyConf = null))
        assertEquals(old, BlendAnalysis.fromJson(old.toJson()))
        for (broken in listOf(
            bars.copy(localKey = null), bars.copy(localKeyConf = null),
            bars.copy(localKey = emptyList()), bars.copy(localKeyConf = listOf(0)),
            bars.copy(localKey = bars.low.map { -2 }), bars.copy(localKey = bars.low.map { 24 }),
            bars.copy(localKeyConf = bars.low.map { -1 }), bars.copy(localKeyConf = bars.low.map { 101 }),
        )) assertNull(BlendAnalysis.fromJson(a.copy(bars = broken).toJson()))
    }
}
