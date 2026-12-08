package com.folzy.sonar.features.player

import com.folzy.sonar.playback.SoundStore
import com.folzy.sonar.playback.fx.EqMath
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class EqualizerLogicTest {
    private val bass = EqMath.presets.first { it.name == "Басы" }
    private val own = EqMath.Preset("Мой бас", bass.gains)
    private val custom = EqMath.flat.mapIndexed { i, _ -> if (i == 3) 4.0 else 0.0 }
    private val loud = { key: String -> "<$key>" }

    private fun summary(gains: List<Double>, enabled: Boolean = true, user: List<EqMath.Preset> = emptyList()) =
        EqualizerLogic.summary(gains, enabled, user, loud)

    @Test
    fun disabledWinsOverEverything() {
        assertEquals("<Выключен>", summary(bass.gains, enabled = false))
        assertEquals("<Выключен>", summary(EqMath.flat, enabled = false))
    }

    @Test
    fun flatCurveIsRovno() {
        assertEquals("<Ровно>", summary(EqMath.flat))
        assertEquals("<Ровно>", summary(EqMath.flat.map { 0.04 }))
    }

    @Test
    fun builtinPresetNameIsTranslated() {
        assertEquals("<Басы>", summary(bass.gains))
    }

    @Test
    fun userPresetNameIsShownAsIs() {
        assertEquals("Мой бас", summary(bass.gains, user = listOf(own)))
    }

    @Test
    fun unknownCurveIsCustom() {
        assertEquals("<Своя кривая>", summary(custom))
    }

    @Test
    fun userPresetBeatsBuiltinWithSameCurve() {
        val match = EqualizerLogic.matching(bass.gains, listOf(own))
        assertEquals(EqualizerMatch("Мой бас", builtin = false), match)
    }

    @Test
    fun builtinPresetMatchedWithoutUserOnes() {
        assertEquals(EqualizerMatch("Басы", builtin = true), EqualizerLogic.matching(bass.gains, listOf(EqMath.Preset("Другой", custom))))
        assertNull(EqualizerLogic.matching(custom, emptyList()))
    }

    @Test
    fun matchToleratesSmallDifference() {
        val nearly = bass.gains.map { it + 0.04 }
        assertEquals("Басы", EqualizerLogic.matching(nearly, emptyList())?.name)
        assertNull(EqualizerLogic.matching(bass.gains.map { it + 0.2 }, emptyList()))
    }

    @Test
    fun sliderMiddleIsZeroAndEdgesAreLimits() {
        assertEquals(0.0, EqualizerLogic.gainAt(0.5))
        assertEquals(-12.0, EqualizerLogic.gainAt(0.0))
        assertEquals(12.0, EqualizerLogic.gainAt(1.0))
        assertEquals(12.0, EqualizerLogic.gainAt(3.0))
        assertEquals(-12.0, EqualizerLogic.gainAt(-1.0))
    }

    @Test
    fun sliderStepsByHalfDecibel() {
        // 0.5 + 0.02 доли ширины = 0.48 дБ → 0.5
        assertEquals(0.5, EqualizerLogic.gainAt(0.52))
        assertEquals(-1.0, EqualizerLogic.gainAt(0.5 - 0.04))
    }

    @Test
    fun withGainChangesOnlyOneBandAndKeepsOriginal() {
        val before = bass.gains
        val after = EqualizerLogic.withGain(before, 4, -3.0)
        assertEquals(-3.0, after[4])
        assertEquals(before.filterIndexed { i, _ -> i != 4 }, after.filterIndexed { i, _ -> i != 4 })
        assertEquals(1.0, before[4])
    }

    @Test
    fun gainLabels() {
        assertEquals("0", EqualizerLogic.gainLabel(0.0))
        assertEquals("+3.5", EqualizerLogic.gainLabel(3.5))
        assertEquals("-2.0", EqualizerLogic.gainLabel(-2.0))
    }

    @Test
    fun scalePositionsAreMonotonicAndInsideRange() {
        val positions = EqMath.frequencies.map(EqualizerLogic::position)
        assertEquals(positions.sorted(), positions)
        assertTrue(positions.all { it in 0.0..1.0 })
        assertEquals(1.0, EqualizerLogic.position(20_000.0), 1e-9)
        assertEquals(20.0, EqualizerLogic.frequencyAt(0.0), 1e-9)
        assertEquals(20_000.0, EqualizerLogic.frequencyAt(1.0), 1e-6)
    }

    @Test
    fun flatCurveIsZeroEverywhere() {
        val points = EqualizerLogic.curve(EqMath.flat)
        assertEquals(EqualizerLogic.CURVE_POINTS, points.size)
        assertTrue(points.all { it.second == 0.0 })
    }

    @Test
    fun bassBoostCurveIsHighAtLowEndAndClamped() {
        val points = EqualizerLogic.curve(bass.gains)
        assertTrue(points.first().second > 3.0)
        assertTrue(points.last().second < 1.0)
        val wild = EqualizerLogic.curve(List(EqMath.BANDS) { 12.0 })
        assertTrue(wild.all { it.second <= EqMath.MAX_DB && it.second >= -EqMath.MAX_DB })
    }

    @Test
    fun userPresetsRoundTrip() {
        val raw = EqualizerUserPresets.encode(listOf(own, EqMath.Preset("Второй", custom)))
        val back = EqualizerUserPresets.parse(raw)
        assertEquals(listOf("Мой бас", "Второй"), back.map { it.name })
        assertEquals(custom, back[1].gains)
    }

    @Test
    fun parseSkipsBrokenBlankWrongSizeAndDuplicates() {
        val raw = """[{"name":" ","gains":${EqMath.flat}},{"name":"Мало","gains":[1,2]},
            |{"name":"Ок","gains":${listOf(99.0) + EqMath.flat.drop(1)}},{"name":"Ок","gains":${EqMath.flat}}]""".trimMargin()
        val parsed = EqualizerUserPresets.parse(raw)
        assertEquals(listOf("Ок"), parsed.map { it.name })
        assertEquals(12.0, parsed[0].gains[0])
        assertEquals(emptyList(), EqualizerUserPresets.parse("не json"))
        assertEquals(emptyList(), EqualizerUserPresets.parse(null))
        assertEquals("", EqualizerUserPresets.encode(emptyList()))
    }

    @Test
    fun addingPutsNewOnTopReplacesSameNameAndTrims() {
        val first = EqualizerUserPresets.adding("  Один ", custom, emptyList())
        assertEquals(listOf("Один"), first.map { it.name })
        val second = EqualizerUserPresets.adding("Два", bass.gains, first)
        assertEquals(listOf("Два", "Один"), second.map { it.name })
        val replaced = EqualizerUserPresets.adding("Один", bass.gains, second)
        assertEquals(listOf("Один", "Два"), replaced.map { it.name })
        assertEquals(bass.gains, replaced[0].gains)
    }

    @Test
    fun addingIgnoresBlankNameAndCutsLongOne() {
        val list = listOf(own)
        assertEquals(list, EqualizerUserPresets.adding("   ", custom, list))
        val long = EqualizerUserPresets.adding("я".repeat(40), custom, emptyList())
        assertEquals(EqualizerUserPresets.MAX_NAME, long[0].name.length)
    }

    @Test
    fun removingDropsByName() {
        assertEquals(emptyList(), EqualizerUserPresets.removing("Мой бас", listOf(own)).map { it.name })
        assertEquals(1, EqualizerUserPresets.removing("Нет такого", listOf(own)).size)
    }

    @Test
    fun storeUsesIosKey() {
        val memory = object : SoundStore {
            val strings = HashMap<String, String>()
            override fun getString(key: String) = strings[key]
            override fun getBoolean(key: String, default: Boolean) = default
            override fun putString(key: String, value: String) { strings[key] = value }
            override fun putBoolean(key: String, value: Boolean) = Unit
        }
        EqualizerUserPresets.save(memory, listOf(own))
        assertEquals("audio.eq_presets", memory.strings.keys.single())
        assertEquals(listOf("Мой бас"), EqualizerUserPresets.load(memory).map { it.name })
    }
}
