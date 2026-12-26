package com.folzy.sonar.core.blend

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

class SetEnergyTest {
    @Test fun sameTargetsAsDesktopAndIPhone() {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "windows/src/player/blend/set-builder-energy.fixture.json") }.first { it.isFile }
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals(1, root.getValue("version").jsonPrimitive.int)
        val cases = root.getValue("cases").jsonArray
        assertTrue(cases.size >= 8)
        for (item in cases) {
            val row = item.jsonObject
            val points = row.getValue("points").jsonArray.map { it.jsonPrimitive.int }
            val energy = SetEnergy(points[0], points[1], points[2])
            val count = row.getValue("count").jsonPrimitive.int
            val offset = row.getValue("offset").jsonPrimitive.int
            val lo = row.getValue("lo").jsonPrimitive.double
            val hi = row.getValue("hi").jsonPrimitive.double
            for ((i, expected) in row.getValue("expected").jsonArray.withIndex()) {
                assertEquals(expected.jsonPrimitive.double, energy.target(i + offset, count, lo, hi), 1e-9,
                    row.getValue("name").jsonPrimitive.content + " #$i")
            }
        }
    }

    private fun input(levels: List<Int>) = levels.mapIndexed { i, level ->
        SetInput("sc:$i", 120.0, 0, -18.0 + 12 * level / 100.0)
    }

    @Test fun oneGlobalRangeAcrossPinsAndOnePeakForAWholeSet() {
        val tracks = input(listOf(0, 100, 50, 75, 25))
        val targets = assertNotNull(SetEnergy(0, 100, 0).targets(tracks, 5))
        assertEquals(BlendParty.trackEnergy(-6.0, 120.0), targets(2), 1e-9)
        val next = SetSlots.order(tracks, tracks.indices.toList(), setOf(0, 1), SetCurve.RISE, false, targets)
        assertEquals(listOf(0, 1, 3, 2, 4), next)
    }

    @Test fun timedSetReachesThePeakAndTheEndFromTheEntireLibrary() {
        val levels = listOf(65, 10, 80, 35, 50, 25, 90, 0, 60, 15, 95, 40, 55, 20, 100, 5, 70, 30)
        val tracks = input(levels)
        val targets = assertNotNull(SetEnergy(0, 100, 0).targets(tracks, 7))
        val order = SetSlots.order(tracks, tracks.indices.toList(), emptySet(), SetCurve.RISE, false, targets)
        val actual = order.take(7).map { levels[it] }
        assertEquals(0, actual.first())
        assertTrue(actual[3] >= 90, actual.toString())
        assertTrue(actual.last() <= 15, actual.toString())
        assertEquals(tracks.indices.toList(), order.sorted())
    }

    @Test fun presetSeedsAndUnknownAnalysis() {
        assertEquals(SetEnergy(0, 50, 100), SetEnergy.preset(SetCurve.RISE))
        assertEquals(SetEnergy(100, 50, 0), SetEnergy.preset(SetCurve.FALL))
        assertEquals(SetEnergy(50, 50, 50), SetEnergy.preset(SetCurve.FLAT))
        assertEquals(SetEnergy(0, 100, 0), SetEnergy.preset(SetCurve.WAVE))
        assertNull(SetEnergy(10, 80, 20).targets(listOf(SetInput("sc:1", null, 0, null)), 1))
        assertFailsWith<IllegalArgumentException> { SetEnergy(-1, 10, 90) }
        assertFailsWith<IllegalArgumentException> { SetEnergy(0, 101, 0) }
    }
}
