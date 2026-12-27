package com.folzy.sonar.core.blend

import java.io.File
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import org.junit.Test

class BlendPulseTest {
    @Serializable private data class Fixture(
        val beatMs: Int, val firstMs: Int, val driftMs: List<Int>, val octaves: List<List<JsonPrimitive>>,
    )

    private val fixture = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "windows/src/player/blend/pulse.fixture.json") }
        .first { it.isFile }
        .let { Json.decodeFromString<Fixture>(it.readText()) }

    private fun signal(drift: List<Int>, weights: List<Double> = List(4) { 1.0 }): FloatArray {
        val rate = BlendFeatures.SAMPLE_RATE
        val duration = (fixture.firstMs + fixture.beatMs * drift.size) / 1000.0 + 2
        val samples = FloatArray(rate * maxOf(14, ceil(duration).toInt()))
        for ((j, offset) in drift.withIndex()) {
            val t = fixture.firstMs + j * fixture.beatMs + offset
            val at = BlendMath.jsRoundInt(t.toDouble() * rate / 1000)
            var i = 0
            while (i < 0.12 * rate) {
                samples[at + i] = (weights[j % 4] * exp(-i / (0.035 * rate)) * sin(2 * PI * 75 * i / rate)).toFloat()
                i++
            }
        }
        return samples
    }

    private fun profile(samples: FloatArray): BlendBars {
        val bar = fixture.beatMs * 4.0
        return BlendStructure.barFeatures(BlendFeatures.frames(samples), List(6) { fixture.firstMs + it * bar }, bar).bars
    }

    @Test fun localDriftDoesNotBorrowConfidenceFromTheIntro() {
        for (sign in listOf(-1, 1)) {
            val pulse = assertNotNull(profile(signal(fixture.driftMs.map { it * sign })).pulse)
            assertTrue(pulse[0] >= 90 && pulse[1] >= 90)
            assertTrue(pulse[3] in 0 until 60)
            assertTrue(pulse[4] in 0 until 20)
            assertEquals(-1, pulse[5])
        }
    }

    @Test fun fullAnalysisKeepsTheStableBodyButRejectsTheDriftingEnding() {
        for (sign in listOf(-1, 1)) {
            val offsets = List(64 * 4) { 0 } + fixture.driftMs.map { it * sign } + (119 * sign)
            val a = BlendAnalyzer.analyze(signal(offsets), "sc:1")
            assertEquals(120.0, a.bpm, 0.05)
            assertTrue(a.gridStable)
            val pulse = assertNotNull(a.bars.pulse)
            assertTrue(pulse.first() >= 90)
            assertTrue(pulse.last() in 0 until 35)
            assertTrue(BlendPulse.localSync(a.bars, a.bars, 0, 0, 4, 1.0))
            assertFalse(BlendPulse.localSync(a.bars, a.bars, pulse.size - 4, 0, 4, 1.0))
            assertEquals(a, BlendAnalysis.fromJson(a.toJson()))
        }
    }

    @Test fun strongWeakEvenAndSilentBeats() {
        for ((weights, mask) in listOf(
            listOf(1.0, 0.15, 1.0, 0.15) to 5,
            listOf(0.15, 1.0, 0.15, 1.0) to 10,
            List(4) { 1.0 } to 15,
            List(4) { 0.0 } to 0,
        )) {
            val bars = profile(signal(List(20) { 0 }, weights))
            assertEquals(List(5) { mask } + 0, bars.accents)
        }
    }

    @Test fun repeatedAttacksOutsideTheGridDoNotCountAsMissingObservations() {
        val steady = profile(signal(List(20) { 0 }))
        for (offset in listOf(170, 210, 240)) {
            val bars = profile(signal(List(20) { offset }))
            assertEquals(List(5) { 0 } + (-1), bars.pulse)
            assertFalse(BlendPulse.localSync(bars, steady, 0, 0, 5, 1.0))
        }
        val frames = BlendFeatures.frames(signal(emptyList()))
        val profile = BlendPulse.localPulse(frames, List(4) { 0.0 }, 2000.0, listOf(0x1111, 0x00ee, 0x0222, 0x8888))
        assertEquals(listOf(-1, -1, 0, 0), profile.pulse)
    }

    private fun track(ref: String, bpm: Double = 128.0, mask: Int = 15, pulse: (Int) -> Int = { 95 }): BlendAnalysis {
        val a = BlendFixtures.track(ref, bpm)
        val n = a.bars.low.size
        return a.copy(version = 2, bars = a.bars.copy(
            kicks = List(n) { 0x1111 }, pulse = List(n, pulse), accents = List(n) { mask },
        ))
    }

    @Test fun octaveDependsOnDirectionAndAccentParity() {
        assertEquals(11, fixture.octaves.size)
        for (v in fixture.octaves) {
            val a = track("a", v[0].double, v[2].int)
            val b = track("b", v[1].double, v[3].int)
            val choices = BlendPlanner.plan(a, b, BlendFixtures.opts)
            assertTrue(choices.isNotEmpty())
            val expected = v[4].boolean
            assertEquals(expected, choices.any { it.sync }, v.toString())
            for (plan in choices) for (bar in listOf(0.0, plan.bars / 2.0, plan.bars.toDouble())) {
                val bpm = BlendMix.tempoAt(plan, bar)
                val rate = bpm?.let { it * plan.beatRatio / b.bpm } ?: BlendFixtures.opts.rateB
                assertEquals(1.0, rate, 0.00001)
            }
            if (!expected) assertTrue(choices.none { it.kind == BlendKind.BASS || it.kind == BlendKind.DROP })
        }
    }

    @Test fun unreliableEntryOrEndingBlocksOnlySyncAndAutomaticBassAndDrop() {
        val a = track("a")
        val b = track("b")
        assertTrue(BlendPlanner.plan(a, b, BlendFixtures.opts).any { it.sync })
        for ((left, right) in listOf(
            track("a") { if (it >= 40) 10 else 95 } to b,
            a to track("b") { if (it < 18) 10 else 95 },
        )) {
            val choices = BlendPlanner.plan(left, right, BlendFixtures.opts)
            assertTrue(choices.isNotEmpty())
            assertTrue(choices.none { it.sync || it.kind == BlendKind.BASS || it.kind == BlendKind.DROP })
            assertTrue(choices.all { it.parts[ScorePart.TEMPO] == 0.0 })
            val manual = BlendPlanner.plan(left, right, BlendFixtures.opts.copy(type = BlendType.BASS))
            assertTrue(manual.any { !it.sync && it.kind == BlendKind.BASS && it.bassSwapBar == null })
        }
    }

    @Test fun legacyMapsAndUnobservedBeatsDoNotInventAccentEvidence() {
        val a = track("a", 70.0).bars
        val b = track("b", 140.0, 5).bars
        val early = a.copy(pulse = null, accents = null)
        val old = b.copy(pulse = null, accents = null, kicks = null)
        assertTrue(BlendPulse.localSync(early, old, 0, 0, 4, 2.0))
        assertFalse(BlendPulse.localSync(early, b, 0, 0, 4, 2.0))
        assertTrue(BlendPulse.localSync(a.copy(pulse = listOf(-1, 60, 35, 60)), b, 0, 0, 4, 2.0))
        assertFalse(BlendPulse.localSync(a.copy(pulse = listOf(35, 60, -1, 59)), b, 0, 0, 4, 2.0))
        assertFalse(BlendPulse.localSync(a, b.copy(accents = listOf(5)), 0, 0, 4, 2.0))
        assertFalse(BlendPulse.localSync(a, b.copy(accents = listOf(5, 5, 10)), 0, 0, 4, 2.0))
        assertFalse(BlendPulse.localSync(a.copy(accents = List(4) { 5 }), b, 0, 0, 4, 2.0))
    }

    @Test fun cacheAcceptsOnlyCompleteValidProfilesOrLegacyMaps() {
        val a = track("a")
        val early = a.copy(bars = a.bars.copy(pulse = null, accents = null))
        val old = early.copy(version = 1, bars = early.bars.copy(kicks = null))
        for (map in listOf(old, early, a)) assertEquals(map, BlendAnalysis.fromJson(map.toJson()))
        for (broken in listOf(
            a.bars.copy(pulse = null), a.bars.copy(accents = null),
            a.bars.copy(pulse = listOf(1)), a.bars.copy(accents = emptyList()),
            a.bars.copy(pulse = a.bars.low.map { -2 }), a.bars.copy(pulse = a.bars.low.map { 101 }),
            a.bars.copy(accents = a.bars.low.map { -1 }), a.bars.copy(accents = a.bars.low.map { 16 }),
        )) assertNull(BlendAnalysis.fromJson(a.copy(bars = broken).toJson()))
    }
}
