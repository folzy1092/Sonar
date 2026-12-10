package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Тональности сведения (docs/BLEND.md §7.4, §14) — порт `ios/SonarTests/BlendCamelotTests.swift`
// ↔ `windows/src/player/blend/camelot.test.ts`; менять во всех местах.

class BlendCamelotTest {
    private val keyC = 0
    private val keyCSharp = 1
    private val keyD = 2
    private val keyF = 5
    private val keyG = 7
    private val aMinor = 21
    private val eMinor = 16

    @Test
    fun namesOnWheel() {
        assertEquals("8B", BlendCamelot.name(keyC))
        assertEquals("8A", BlendCamelot.name(aMinor))
        assertEquals("9B", BlendCamelot.name(keyG))
        assertEquals("7B", BlendCamelot.name(keyF))
        assertEquals("9A", BlendCamelot.name(eMinor))
        assertEquals("—", BlendCamelot.name(null))
    }

    @Test
    fun all24KeysAreDistinctCells() {
        val cells = (0 until 24).map { BlendCamelot.name(it) }.toSet()
        assertEquals(24, cells.size)
        for (k in 0 until 24) assertTrue(BlendCamelot.camelot(k).num >= 1)
    }

    @Test
    fun compatSameAndNeighbours() {
        assertEquals(1.0, BlendCamelot.compat(keyC, keyC))
        assertEquals(1.0, BlendCamelot.compat(keyC, keyG))
        assertEquals(1.0, BlendCamelot.compat(keyC, keyF))
        assertEquals(0.6, BlendCamelot.compat(keyC, keyD))
        assertEquals(0.0, BlendCamelot.compat(keyC, keyCSharp))
    }

    @Test
    fun compatMajorMinorOnlySameNumber() {
        assertEquals(1.0, BlendCamelot.compat(keyC, aMinor))
        assertEquals(1.0, BlendCamelot.compat(aMinor, keyC))
        assertEquals(0.0, BlendCamelot.compat(keyC, eMinor))
    }

    @Test
    fun unknownKeyIsMiddleWithoutShiftOrClash() {
        val unknown = CamelotMatch(BlendCamelot.UNKNOWN_SCORE, 0.0, false)
        assertEquals(unknown, BlendCamelot.keyMatch(null, keyC, allowShift = true))
        assertEquals(unknown, BlendCamelot.keyMatch(keyC, null, allowShift = false))
    }

    @Test
    fun compatibleWithoutShift() {
        assertEquals(CamelotMatch(1.0, 0.0, false), BlendCamelot.keyMatch(keyC, keyG, allowShift = true))
    }

    @Test
    fun incompatibleNeedsShiftOrClashes() {
        assertEquals(CamelotMatch(1.0, -1.0, false), BlendCamelot.keyMatch(keyC, keyCSharp, allowShift = true))
        assertEquals(CamelotMatch(0.0, 0.0, true), BlendCamelot.keyMatch(keyC, keyCSharp, allowShift = false))
    }

    @Test
    fun shiftNeverExceedsMax() {
        for (b in 0 until 24) {
            val m = BlendCamelot.keyMatch(keyC, b, allowShift = true)
            assertTrue(abs(m.shift) <= BlendCamelot.MAX_SHIFT)
        }
    }

    @Test
    fun linkedSpeedShiftsPitchItself() {
        val rate = 2.0.pow(-1.0 / 12)
        val m = BlendCamelot.keyMatch(keyC, keyCSharp, driftB = 12 * log2(rate), allowShift = false)
        assertEquals(CamelotMatch(1.0, 0.0, false), m)
    }

    @Test
    fun fractionalDriftGivesFractionalShift() {
        val m = BlendCamelot.keyMatch(keyC, keyC, driftB = 0.5, allowShift = true)
        assertFalse(m.clash)
        assertEquals(-0.5, m.shift, 0.005)
    }

    @Test
    fun jsArithmetic() {
        assertEquals(11, BlendMath.mod(-1, 12))
        assertEquals(11.5, BlendMath.mod(-0.5, 12.0))
        assertEquals(3.0, BlendMath.jsRound(2.5))
        assertEquals(-2.0, BlendMath.jsRound(-2.5))
        assertEquals(1.23, BlendMath.round(1.23456, 2))
    }
}
