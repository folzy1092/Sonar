package com.folzy.sonar.core.blend

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class BlendMaterialTest {
    private val options = BlendFixtures.opts.copy(timing = BlendTiming.Auto)

    private fun sample(ref: String, seconds: Double, level: Double, fade: Boolean = false): BlendAnalysis {
        val rate = 11025
        val n = (seconds * rate).roundToInt()
        val mono = FloatArray(n) { i ->
            val gain = if (fade) (1 - i.toDouble() / n).pow(2) else 1.0
            (gain * level * sin(i * 2 * PI * 220 / rate)).toFloat()
        }
        return BlendAnalyzer.analyze(mono, ref)
    }

    @Test
    fun quietAmbientFadeAndLoudEnd() {
        val quiet = sample("quiet", 8.0, 0.00001)
        val fade = sample("fade", 8.0, 0.7, true)
        val loud = sample("loud", 8.0, 0.8)
        assertTrue(quiet.endMs > 7900)
        assertTrue(fade.endMs < quiet.endMs)
        assertTrue(loud.endMs > 7900)
        for (a in listOf(quiet, fade, loud)) {
            assertNull(BlendTailAnalysis.analyze(a).coda)
            for (p in BlendPlanner.plan(a, loud, options)) {
                assertTrue(p.inMs >= 0 && p.outMs >= 0)
                assertTrue(p.endAMs <= a.durationMs - 300)
            }
        }
    }

    @Test
    fun shortJinglesDoNotUseTrailingSilenceToFit() {
        val a = sample("a", 0.4, 0.6)
        val b = sample("b", 0.8, 0.3)
        assertTrue(BlendPlanner.plan(a, b, options).isEmpty())
        assertTrue(BlendPlanner.plan(b, a, options).isEmpty())
        val long = BlendFixtures.track("long", bpm = 120.0)
        val short = BlendFixtures.track("short", bpm = 120.0, nBars = 1, tailMs = 28000.0)
        assertFalse(BlendTailAnalysis.fitsMaterial(long, short, 100000.0, 120000.0, -1.0, 1000.0, true))
        assertTrue(BlendPlanner.plan(long, short, options).isEmpty())
    }

    @Test
    fun confirmedPauseBeforeLoudEndingRemainsIntact() {
        fun track(end: Int, confidence: Double) = BlendFixtures.track("a", bpm = 120.0, tailMs = 0.0)
            .copy(sections = listOf(BlendSection(52, BlendSectionRole.BREAK, confidence), BlendSection(end, BlendSectionRole.OUTRO, 0.8)))
        val b = BlendFixtures.track("b", bpm = 120.0)
        val a = track(60, 0.8)
        val plans = BlendPlanner.plan(a, b, options)
        assertTrue(plans.isNotEmpty())
        for (p in plans) {
            assertTrue(p.outMs >= 120000)
            val dry = if (p.kind == BlendKind.ECHO) 1000 else 0
            assertTrue(p.endAMs + dry <= a.durationMs - 300)
        }
        assertTrue(BlendPlanner.plan(track(63, 0.8), b, options).isEmpty())
        assertTrue(BlendPlanner.plan(track(63, 0.3), b, options).isNotEmpty())
    }
}
