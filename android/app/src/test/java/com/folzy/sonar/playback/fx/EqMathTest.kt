package com.folzy.sonar.playback.fx

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Числа и разбор — как `PlayerSettingsTests` / `PlayerDSP.swift` на iPhone. Контрольные коэффициенты посчитаны отдельно
// (Python, те же формулы RBJ), поэтому тест ловит и опечатку в формуле, и расхождение с iOS.
class EqMathTest {
    private val sr = 48_000.0

    private fun assertCoefficients(expected: List<Double>, b: Biquad) {
        val actual = listOf(b.b0, b.b1, b.b2, b.a1, b.a2)
        expected.indices.forEach { assertEquals(expected[it], actual[it], 1e-9, "коэффициент $it") }
    }

    @Test
    fun bandsAreAsOnIos() {
        assertEquals(12, EqMath.frequencies.size)
        assertEquals(32.0, EqMath.frequencies.first())
        assertEquals(20000.0, EqMath.frequencies.last())
        assertEquals(12.0, EqMath.MAX_DB)
        assertEquals(1.1, EqMath.Q)
        assertEquals("audio.eq", EqMath.GAINS_KEY)
        assertEquals("audio.eq_enabled", EqMath.ENABLED_KEY)
    }

    @Test
    fun peakingCoefficientsMatchReference() {
        assertCoefficients(
            listOf(1.0401184174597637, -1.9029606462846462, 0.8792628012272546, -1.9029606462846462, 0.9193812186870185),
            Biquad.peaking(1000.0, 6.0, 1.1, sr),
        )
    }

    @Test
    fun lowShelfCoefficientsMatchReference() {
        assertCoefficients(
            listOf(1.0010286296030753, -1.9950095486568702, 0.9940056417688049, -1.9950157146598035, 0.9950281053689474),
            Biquad.lowShelf(32.0, 6.0, sr),
        )
    }

    @Test
    fun highShelfCoefficientsMatchReference() {
        assertCoefficients(
            listOf(0.8826387468254823, 1.2233301174953775, 0.4717102109815352, 1.1581310603388273, 0.4195480149635677),
            Biquad.highShelf(20000.0, -6.0, sr),
        )
    }

    @Test
    fun peakingResponseAtBandCenterEqualsGain() {
        for (gain in listOf(-12.0, -3.0, 6.0, 12.0)) {
            assertEquals(gain, Biquad.peaking(1000.0, gain, EqMath.Q, sr).responseDb(1000.0, sr), 1e-6)
        }
    }

    @Test
    fun peakingIsFlatFarFromBand() {
        val filter = Biquad.peaking(1000.0, 12.0, EqMath.Q, sr)
        assertEquals(0.0, filter.responseDb(32.0, sr), 0.2)
        assertEquals(0.0, filter.responseDb(16000.0, sr), 0.2)
    }

    @Test
    fun shelvesReachFullGainAtTheEdges() {
        assertEquals(12.0, Biquad.lowShelf(32.0, 12.0, sr).responseDb(2.0, sr), 0.2)
        assertEquals(0.0, Biquad.lowShelf(32.0, 12.0, sr).responseDb(8000.0, sr), 0.1)
        assertEquals(-12.0, Biquad.highShelf(20000.0, -12.0, sr).responseDb(23900.0, sr), 1.0)
        assertEquals(0.0, Biquad.highShelf(20000.0, -12.0, sr).responseDb(500.0, sr), 0.1)
    }

    @Test
    fun filtersOfCurveUseShelvesOnEdgesAndSkipFlatBands() {
        val gains = MutableList(12) { 0.0 }
        gains[0] = 4.0
        gains[5] = 6.0
        gains[11] = -3.0
        val filters = EqMath.filters(gains, sr)
        assertEquals(Biquad.lowShelf(32.0, 4.0, sr), filters[0])
        assertEquals(Biquad.peaking(1000.0, 6.0, EqMath.Q, sr), filters[5])
        assertEquals(Biquad.highShelf(20000.0, -3.0, sr), filters[11])
        assertTrue(filters[3].isIdentity)
    }

    @Test
    fun bandAboveNyquistHasNoFilter() {
        val gains = List(12) { 6.0 }
        val filters = EqMath.filters(gains, 22_050.0)
        assertFalse(filters[8].isIdentity)
        assertTrue(filters[9].isIdentity)
        assertTrue(filters[10].isIdentity)
        assertTrue(filters[11].isIdentity)
    }

    @Test
    fun parseTakesTwelveNumbersAndClamps() {
        val raw = "0,1.5,-2,3,4,5,6,7,8,9,10,20"
        val gains = EqMath.parse(raw)
        assertEquals(listOf(0.0, 1.5, -2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0, 12.0), gains)
    }

    @Test
    fun parseOfBrokenInputIsFlat() {
        assertEquals(EqMath.flat, EqMath.parse(""))
        assertEquals(EqMath.flat, EqMath.parse("1,2,3"))
        assertEquals(EqMath.flat, EqMath.parse("0,0,0,0,0,0,0,0,0,0,0,x"))
        assertEquals(EqMath.flat, EqMath.parse("0,0,0,0,0,0,0,0,0,0,0,NaN"))
    }

    @Test
    fun encodeAndParseRoundTrip() {
        for (preset in EqMath.presets) {
            assertEquals(preset.gains, EqMath.parse(EqMath.encode(preset.gains)), preset.name)
        }
        assertEquals("0,1.5,-2,0,0,0,0,0,0,0,0,12", EqMath.encode(listOf(0.0, 1.5, -2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 30.0)))
    }

    @Test
    fun clampIsTwelveDbWithTenthStep() {
        assertEquals(12.0, EqMath.clamp(99.0))
        assertEquals(-12.0, EqMath.clamp(-99.0))
        assertEquals(1.3, EqMath.clamp(1.26))
        assertEquals(0.0, EqMath.clamp(Double.NaN))
    }

    @Test
    fun presetsAreFifteenCurvesOfTwelveBands() {
        assertEquals(15, EqMath.presets.size)
        assertTrue(EqMath.presets.all { it.gains.size == 12 && it.gains.all { g -> g in -12.0..12.0 } })
        assertEquals("Нейтральный", EqMath.presets.first().name)
        assertEquals(listOf(7.0, 6.0, 5.0, 3.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), EqMath.presets.first { it.name == "Басы" }.gains)
    }

    @Test
    fun presetMatchingFindsPresetOrNull() {
        val bass = EqMath.presets.first { it.name == "Басы" }
        assertEquals("Басы", EqMath.presetMatching(bass.gains)?.name)
        assertEquals("Нейтральный", EqMath.presetMatching(EqMath.flat)?.name)
        assertNull(EqMath.presetMatching(List(12) { 1.0 }))
    }

    @Test
    fun isFlatToleratesTinyGains() {
        assertTrue(EqMath.isFlat(EqMath.flat))
        assertTrue(EqMath.isFlat(List(12) { 0.04 }))
        assertFalse(EqMath.isFlat(List(12) { 0.05 }))
    }

    @Test
    fun labelsAreShort() {
        assertEquals("32", EqMath.label(32.0))
        assertEquals("1k", EqMath.label(1000.0))
        assertEquals("12k", EqMath.label(12000.0))
    }
}
