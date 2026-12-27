package com.folzy.sonar.core.blend

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class BlendSectionsTest {
    private data class Block(
        val first: Double, val last: Double, val density: Double, val group: Int, val role: BlendSectionRole = BlendSectionRole.UNKNOWN,
    )

    private val fixture = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "windows/src/player/blend/sections.fixture.json") }
        .first { it.isFile }
        .let { Json.parseToJsonElement(it.readText()).jsonObject.getValue("blocks").jsonArray }
        .map { row ->
            val f = row.jsonArray.map { it.jsonPrimitive }
            Block(f[0].double, f[1].double, f[2].double, f[3].int, BlendSectionRole.valueOf(f[4].content.uppercase()))
        }

    private fun describe(blocks: List<Block>, knownBars: Int = 8): List<BlendSection> {
        val n = blocks.size * 8
        val energy = List(n) { i ->
            val x = blocks[i / 8]
            x.first + (x.last - x.first) * (i % 8) / 7
        }
        val bars = BlendBars(energy, energy.map { it * 0.88 }, energy.map { it * 0.7 }, List(n) { blocks[it / 8].density })
        val phrases = blocks.indices.map { BlendPhrase(it * 8, PhraseKind.BODY) }
        val chroma = List(n) { i ->
            FloatArray(12).apply { if (i % 8 < knownBars) this[blocks[i / 8].group * 3 + i % 2] = 1f }
        }
        return BlendSections.sectionsOf(bars, chroma, phrases)
    }

    @Test fun recoversSixRolesByPositionDynamicsAndRepetition() {
        val result = describe(fixture)
        assertEquals(fixture.map { it.role }, result.map { it.role })
        assertTrue(result.withIndex().all { (i, x) -> x.bar == i * 8 && x.confidence in 0.7..1.0 })
    }

    @Test fun loopSinglePeakAndSimilarEnvelopeAreNotChoruses() {
        for (blocks in listOf(
            List(10) { Block(0.6, 0.6, 0.7, 1) },
            listOf(Block(0.6, 0.6, 0.5, 1), Block(1.0, 1.0, 0.9, 2), Block(0.63, 0.63, 0.52, 3)),
        )) assertTrue(describe(blocks).all { it.role == BlendSectionRole.UNKNOWN && it.confidence == 0.0 })
        val modified = fixture.toMutableList().apply { this[6] = this[6].copy(group = 3) }
        assertFalse(describe(modified).any { it.role == BlendSectionRole.CHORUS })
        assertFalse(describe(fixture, 5).any { it.role == BlendSectionRole.CHORUS })
        assertEquals(2, describe(fixture, 6).count { it.role == BlendSectionRole.CHORUS })
    }

    @Test fun rejectsUnknownWireRolesMissingSectionsAndMismatchedPhraseStarts() {
        val a = BlendFixtures.track("a")
        val full = a.copy(
            version = 2, bars = a.bars.copy(kicks = a.bars.low.map { 0x1111 }),
            sections = a.phrases.map { BlendSection(it.bar, BlendSectionRole.VERSE, 0.8) },
        )
        assertEquals(full, BlendAnalysis.fromJson(full.toJson()))
        val early = full.copy(sections = null)
        assertEquals(early, BlendAnalysis.fromJson(early.toJson()))
        assertNull(BlendAnalysis.fromJson(full.toJson().replace("verse", "verseX")))
        val sections = assertNotNull(full.sections)
        for (bad in listOf(
            sections.drop(1), sections.map { it.copy(bar = it.bar + 1) }, sections.map { it.copy(confidence = 1.1) },
        )) assertNull(BlendAnalysis.fromJson(full.copy(sections = bad).toJson()))
    }

    @Test fun singleInstrumentalDropProtectsTwoSustainedBars() {
        val a = BlendFixtures.track("a")
        val opts = BlendFixtures.opts.copy(timing = BlendTiming.Auto, cutSec = 8.0)
        fun plans(last: Double) = BlendPlanner.plan(a.copy(
            phrases = listOf(BlendPhrase(0, PhraseKind.BODY), BlendPhrase(62, PhraseKind.DROP)),
            bars = a.bars.copy(energy = List(62) { 0.3 } + listOf(0.95, last))
        ), BlendFixtures.track("b"), opts)
        val top = plans(0.95)
        assertTrue(top.any { it.cutOutMs > 0 })
        assertTrue(top.filter { it.cutOutMs > 0 }.all { it.parts.getValue(ScorePart.CUT) <= 0.15 })
        assertEquals(0.0, top.first().cutOutMs)
        assertTrue(top.first().parts.getValue(ScorePart.CUT) > 0.15)
        assertTrue(plans(0.3).any { it.cutOutMs > 0 && it.parts.getValue(ScorePart.CUT) > 0.15 })
    }

    @Test fun protectsChorusBreakAndLastWordOnlyInAutoTiming() {
        val opts = BlendFixtures.opts.copy(timing = BlendTiming.Auto)
        val a = BlendFixtures.track("a")
        val b = BlendFixtures.track("b")
        val baseline = BlendPlanner.plan(a, b, opts)
        assertTrue(baseline.any { it.cutOutMs > 0 })
        fun compare(next: List<TransitionPlan>) {
            assertEquals(0.0, next.first().cutOutMs)
            for (p in baseline.filter { it.cutOutMs > 0 }) {
                val same = next.find { it.kind == p.kind && it.inMs == p.inMs && it.outMs == p.outMs && it.bars == p.bars }
                if (same != null) assertTrue(same.parts.getValue(ScorePart.CUT) < p.parts.getValue(ScorePart.CUT))
            }
        }
        val vocal = BlendVocalTiming(0.95, listOf(BlendVocalTiming.Span(117000.0, 119800.0, BlendVocalTiming.Role.MAIN)))
        compare(BlendPlanner.plan(a, b, opts.copy(vocalsA = vocal)))
        fun marked(role: BlendSectionRole, score: Double = 0.9) = a.copy(sections = listOf(BlendSection(56, role, score)))
        for (role in listOf(BlendSectionRole.CHORUS, BlendSectionRole.BREAK)) {
            compare(BlendPlanner.plan(marked(role), b, opts))
            assertEquals(baseline, BlendPlanner.plan(marked(role, 0.69), b, opts))
        }
        assertEquals(baseline, BlendPlanner.plan(marked(BlendSectionRole.UNKNOWN), b, opts))
        val requested = opts.copy(timing = BlendTiming.StartBefore(24.0))
        assertEquals(BlendPlanner.plan(a, b, requested), BlendPlanner.plan(marked(BlendSectionRole.CHORUS), b, requested))
    }
}
