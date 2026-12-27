package com.folzy.sonar.core.blend

import com.folzy.sonar.playback.blend.TransitionClip
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Test

/** Общие векторы с Windows (`wall-time.test.ts`) и iOS: время отрезка перехода на часах. */
class BlendWallTimeTest {
    @Serializable private data class Vector(
        val name: String, val kind: String, val sync: Boolean, val bars: Int, val tempoA: Double, val tempoB: Double,
        val beatRatio: Double, val fromBar: Double, val toBar: Double, val smoothMs: Double, val heldMs: Double,
    )
    @Serializable private data class Fixture(val cases: List<Vector>)

    @Test
    fun sharedWallTimeVectors() {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "windows/src/player/blend/wall-time.fixture.json") }
            .first { it.isFile }
        val fixture = Json.decodeFromString<Fixture>(file.readText())
        assertTrue(fixture.cases.isNotEmpty())
        for (v in fixture.cases) {
            val plan = BlendFixtures.planOf(BlendKind.valueOf(v.kind.uppercase())) {
                it.copy(sync = v.sync, bars = v.bars, inAtBar = 0, tempoA = v.tempoA, tempoB = v.tempoB, beatRatio = v.beatRatio)
            }
            assertEquals(v.smoothMs, BlendTimeline.plannedWallMs(plan, v.fromBar, v.toBar, held = false), 1e-6, v.name)
            assertEquals(v.heldMs, BlendTimeline.plannedWallMs(plan, v.fromBar, v.toBar, held = true), 1e-6, v.name)
            val clip = TransitionClip(plan, BlendFixtures.track("a", v.tempoA), BlendFixtures.track("b", v.tempoB))
            val last = clip.points[clip.lastBarIndex]
            val expected = BlendTimeline.plannedWallMs(plan, 0.0, clip.first.curves.endBar, held = true)
            assertEquals(expected, 1000.0 * (last.frame - clip.points[1].frame) / TransitionClip.RATE,
                500.0 / TransitionClip.RATE + 1e-6, v.name)
            assertEquals(clip.first.curves.endBar, clip.second.map.bar(last.secondMs), 1e-6, v.name)
            assertEquals(TransitionClip.AFTER * TransitionClip.RATE, clip.frames - last.frame, v.name)
        }
    }
}
