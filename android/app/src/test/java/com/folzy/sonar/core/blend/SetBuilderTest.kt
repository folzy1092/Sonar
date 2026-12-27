package com.folzy.sonar.core.blend

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue

// Сет-билдер (docs/PACK_2.md §1) — порт `ios/SonarTests/SetBuilderTests.swift` ↔ `set-builder.test.ts`; менять во
// всех местах. Общий пример — `windows/src/player/blend/set-builder.fixture.json`: порядок на Android обязан совпасть с ПК.

class SetBuilderTest {
    @Test
    fun repeatedRefsUseTheSameOrderAsDesktopAndPhone() {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "shared/studio/set-repeats.json") }.first { it.isFile }
        val examples = Json.parseToJsonElement(file.readText()).jsonArray
        assertTrue(examples.isNotEmpty())
        for (example in examples) {
            val row = example.jsonObject
            val name = row.getValue("name").jsonPrimitive.content
            val curve = SetCurve.valueOf(row.getValue("curve").jsonPrimitive.content.uppercase())
            val songs = row.getValue("input").jsonArray.map {
                val x = it.jsonObject
                SetInput(
                    x.getValue("ref").jsonPrimitive.content, number(x["bpm"])?.double,
                    number(x["key"])?.int, number(x["loudness"])?.double,
                )
            }
            val pins = row.getValue("pins").jsonArray.map { it.jsonPrimitive.int }.toSet()
            val expected = row.getValue("expected").jsonArray.map { it.jsonPrimitive.int }
            val slots = songs.indices.toList()
            val actual = SetSlots.order(songs, slots, pins, curve, rebuild = false)
            assertEquals(expected, actual, name)
            assertTrue(SetSlots.fits(slots, actual, pins), name)
            assertEquals(slots, actual.sorted(), name)
        }
    }

    private class Fixture(
        val input: List<SetInput>,
        val expected: Map<String, Pair<List<String>, Int>>,
        val chain: Map<String, Pair<List<String>, Int>>,
    )

    private fun number(e: kotlinx.serialization.json.JsonElement?): JsonPrimitive? =
        (e as? JsonPrimitive)?.takeIf { it !is JsonNull }

    private fun fixture(): Fixture {
        // тесты идут из `android/app`; общий пример лежит в `windows/` того же репо
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "windows/src/player/blend/set-builder.fixture.json") }
            .firstOrNull { it.exists() }
        assumeTrue("нет общего примера рядом с тестами", file != null)
        val root = Json.parseToJsonElement(file!!.readText()).jsonObject
        val input = root.getValue("input").jsonArray.map { row ->
            val o = row.jsonObject
            SetInput(
                ref = o.getValue("ref").jsonPrimitive.content,
                bpm = number(o["bpm"])?.double,
                key = number(o["key"])?.int,
                loudness = number(o["loudness"])?.double,
            )
        }
        fun cases(name: String) = root.getValue(name).jsonObject.mapValues { (_, v) ->
            val o: JsonObject = v.jsonObject
            o.getValue("order").jsonArray.map { it.jsonPrimitive.content } to o.getValue("jumps").jsonPrimitive.int
        }
        return Fixture(input, cases("expected"), cases("chain"))
    }

    private fun tr(ref: String, bpm: Double, key: Int?, loudness: Double) = SetInput(ref, bpm, key, loudness)

    private fun none(ref: String) = SetInput(ref, null, null, null)

    @Test
    fun camelotDistance() {
        assertEquals(0, SetBuilder.camelotDistance(0, 0))
        assertEquals(0, SetBuilder.camelotDistance(0, 21))
        assertEquals(1, SetBuilder.camelotDistance(0, 7))
        assertEquals(1, SetBuilder.camelotDistance(0, 5))
        assertEquals(2, SetBuilder.camelotDistance(0, 2))
        assertEquals(6, SetBuilder.camelotDistance(0, 6))
        assertEquals(2, SetBuilder.camelotDistance(0, 16))
        assertNull(SetBuilder.camelotDistance(null, 0))
    }

    @Test
    fun bpmHalfAndDouble() {
        assertEquals(0.0, SetBuilder.bpmDiffPct(128.0, 64.0), 0.0)
        assertEquals(0.0, SetBuilder.bpmDiffPct(70.0, 140.0), 0.0)
        assertEquals(4.0, SetBuilder.bpmDiffPct(100.0, 104.0), 1e-9)
        assertEquals(0.0, SetBuilder.bpmDiffPct(0.0, 120.0), 0.0)
    }

    @Test
    fun curves() {
        assertEquals(0.5, SetBuilder.curveTarget(SetCurve.FLAT, 3, 5, 0.2, 0.8, 0.5), 0.0)
        assertEquals(0.8, SetBuilder.curveTarget(SetCurve.RISE, 4, 5, 0.2, 0.8, 0.5), 1e-9)
        assertEquals(0.8, SetBuilder.curveTarget(SetCurve.FALL, 0, 5, 0.2, 0.8, 0.5), 1e-9)
        assertEquals(0.8, SetBuilder.curveTarget(SetCurve.WAVE, 2, 5, 0.2, 0.8, 0.5), 1e-9)
        assertEquals(0.2, SetBuilder.curveTarget(SetCurve.WAVE, 4, 5, 0.2, 0.8, 0.5), 1e-9)
    }

    @Test
    fun fixtureSameOrderAsPC() {
        val f = fixture()
        for (curve in SetCurve.entries) {
            val r = SetBuilder.build(f.input, curve)
            val key = curve.name.lowercase()
            val previous = SetBuilder.build(f.input, curve, SetBuilder.Ranking.TWO_STEP)
            val old = assertNotNull(f.expected[key], key)
            assertEquals(old.first, previous.rows.map { it.ref }, key)
            assertEquals(old.second, previous.jumps, key)
            val want = assertNotNull(f.chain[key], key)
            assertEquals(want.first, r.rows.map { it.ref }, key)
            assertEquals(want.second, r.jumps, key)
            assertTrue(r.jumps <= previous.jumps)
            assertEquals(previous.rows.first(), r.rows.first())
        }
    }

    @Test
    fun equalCostsDoNotMoveTracksOrUnknownTail() {
        val tracks = List(96) { tr("sc:$it", 128.0, 0, -10.0) }
        val input = listOf(none("x"), tracks[0]) + tracks + listOf(none("y"), none("x"))
        for (mode in SetBuilder.Ranking.entries) {
            val r = SetBuilder.build(input, SetCurve.WAVE, mode)
            assertEquals(tracks.map { it.ref } + listOf("x", "y"), r.rows.map { it.ref })
            assertEquals(0, r.jumps)
        }
    }

    @Test
    fun withoutAnalysisGoesLast() {
        val r = SetBuilder.build(fixture().input, SetCurve.FLAT)
        assertEquals(listOf("sc:4", "ym:10"), r.rows.takeLast(2).map { it.ref })
        assertTrue(r.rows.takeLast(2).all { !it.analyzed && !it.jump })
        assertEquals(10, r.analyzed)
    }

    @Test
    fun oneTrack() {
        val r = SetBuilder.build(listOf(tr("a", 120.0, 0, -10.0)), SetCurve.RISE)
        assertEquals(listOf(SetRow("a", 120.0, 0, analyzed = true, jump = false)), r.rows)
        assertEquals(0, r.jumps)
    }

    @Test
    fun allWithoutAnalysisKeepsOrder() {
        val r = SetBuilder.build(listOf(none("a"), none("b"), none("c")), SetCurve.WAVE)
        assertEquals(listOf("a", "b", "c"), r.rows.map { it.ref })
        assertEquals(0, r.analyzed)
    }

    @Test
    fun sameBpmKeyDecides() {
        val input = listOf(tr("c", 125.0, 0, -10.0), tr("fs", 125.0, 6, -10.0), tr("g", 125.0, 7, -10.0), tr("d", 125.0, 2, -10.0))
        assertEquals(listOf("c", "g", "d", "fs"), SetBuilder.build(input, SetCurve.FLAT).rows.map { it.ref })
    }

    @Test
    fun flatStartsNearMean() {
        val input = listOf(tr("a", 120.0, 0, -20.0), tr("b", 124.0, 0, -10.0), tr("c", 128.0, 0, -4.0))
        assertEquals("b", SetBuilder.build(input, SetCurve.FLAT).rows.firstOrNull()?.ref)
    }

    @Test
    fun duplicatesOnce() {
        val r = SetBuilder.build(listOf(tr("a", 120.0, 0, -10.0), tr("a", 120.0, 0, -10.0), none("b"), none("b")), SetCurve.FLAT)
        assertEquals(listOf("a", "b"), r.rows.map { it.ref })
    }

    @Test
    fun jump() {
        assertEquals(1, SetBuilder.build(listOf(tr("a", 120.0, 0, -10.0), tr("b", 150.0, 0, -10.0)), SetCurve.FLAT).jumps)
        assertEquals(0, SetBuilder.build(listOf(tr("a", 120.0, 0, -10.0), tr("b", 122.0, 7, -10.0)), SetCurve.FLAT).jumps)
    }
}
