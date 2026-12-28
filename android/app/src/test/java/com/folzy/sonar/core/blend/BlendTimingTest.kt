package com.folzy.sonar.core.blend

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Test

class BlendTimingTest {
    @Serializable private data class Vocal(val startMs: Double, val endMs: Double)
    @Serializable private data class Vector(
        val name: String, val mode: String, val vocals: Boolean = false, val fade: Boolean = false,
        val lateDrop: Boolean = false, val longIntro: Boolean = false, val seconds: Double? = null,
        val rateA: Double = 1.0, val cut: Double = 30.0, val expectedReason: String?,
        val outMs: Double? = null, val endAMs: Double? = null,
    )
    @Serializable private data class Fixture(val vocalEnd: Vocal, val fade: List<Double>, val cases: List<Vector>)

    private fun track(ref: String, rhythm: List<Double>): BlendAnalysis {
        val n = rhythm.size
        return BlendAnalysis(
            version = BLEND_ANALYSIS_VERSION, ref = ref, durationMs = n * 2000.0 + 1000, startMs = 0.0,
            endMs = n * 2000.0, bpm = 120.0, bpmConf = 0.9, beatMs = 500.0, firstBeatMs = 0.0, downbeat = 0,
            gridStable = true, key = 0, keyConf = 0.8, loudness = -10.0,
            bars = BlendBars(List(n) { 0.8 }, rhythm, List(n) { 0.3 }, rhythm), phrases = emptyList(),
        )
    }

    @Test
    fun sharedTimingVectors() {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "windows/src/player/blend/timing.fixture.json") }
            .first { it.isFile }
        val fixture = Json.decodeFromString<Fixture>(file.readText())
        val reasonNames = mapOf(
            "afterVocal" to BlendTimingReason.AFTER_VOCAL, "beforeFade" to BlendTimingReason.BEFORE_FADE,
        )
        // Ручное начало осталось в Windows. На телефонах проверяем авто и предел среза.
        for (v in fixture.cases.filterNot { it.mode == "startBefore" }) {
            var a = track("a", if (v.fade) List(104) { 0.5 } + fixture.fade else List(112) { 0.5 })
            val b = track("b", List(120) { if (v.longIntro && it < 30) 0.01 else 0.5 })
            if (v.lateDrop) a = a.copy(phrases = listOf(BlendPhrase(102, PhraseKind.DROP)))
            val timing = when (v.mode) {
                "auto" -> BlendTiming.Auto
                "cutLimit" -> BlendTiming.CutLimit
                else -> error("Неизвестный режим: ${v.mode}")
            }
            val vocals = if (v.vocals) BlendVocalTiming(0.9, listOf(
                BlendVocalTiming.Span(fixture.vocalEnd.startMs, fixture.vocalEnd.endMs, BlendVocalTiming.Role.MAIN),
            )) else null
            val plans = BlendPlanner.plan(a, b, PlanOpts(
                type = BlendType.SMOOTH, lengthSec = 8.0, cutSec = v.cut, tempoTolPct = 8.0, keyShift = true,
                rateA = v.rateA, rateB = 1.0, linkedA = false, linkedB = false, timing = timing, vocalsA = vocals,
            ))
            assertTrue(plans.isNotEmpty(), v.name)
            val best = plans.first()
            assertEquals(v.expectedReason?.let(reasonNames::getValue), best.timingReason, v.name)
            v.outMs?.let { assertEquals(it, best.outMs, v.name) }
            v.endAMs?.let { assertEquals(it, best.endAMs, v.name) }
            assertTrue(plans.all { it.cutInMs <= v.cut * 1000 }, v.name)
            assertTrue(plans.all { it.cutOutMs <= v.cut * 1000 }, v.name)
        }
    }
}
