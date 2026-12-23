package com.folzy.sonar.features.home

import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Поле точек Главной — `FieldFrame.swift` / `SonarField.swift`. Числа в тестах посчитаны отдельно, прямо по формулам Swift
 * (на точку, без таблиц), а не снятием значений с Kotlin-кода.
 */
class FieldFrameTest {
    private val eps = 1e-6

    private fun assertNear(expected: Double, actual: Double, message: String = "") =
        assertTrue(abs(expected - actual) < eps, "$message: ожидали $expected, получили $actual")

    // сетка

    @Test
    fun `grid keeps whole cells and centres them`() {
        val grid = FieldGrid(100.0, 50.0, 8.0)
        assertEquals(12, grid.cols)
        assertEquals(6, grid.rows)
        assertNear(2.0, grid.originX)
        assertNear(1.0, grid.originY)
        assertNear(6.0, grid.centerX(0))
        assertNear(5.0, grid.centerY(0))
        assertNear(6.0 + 8 * 11, grid.centerX(11))
    }

    @Test
    fun `grid smaller than a cell is empty`() {
        val grid = FieldGrid(7.9, 100.0, 8.0)
        assertEquals(0, grid.cols)
        assertEquals(12, grid.rows)
        assertEquals(0, FieldGrid(0.0, 0.0, 8.0).rows)
    }

    // порядок фигур

    @Test
    fun `shapes cycle logo orb waves with a morph after each hold`() {
        val grid = FieldGrid(96.0, 96.0, 8.0)
        fun at(t: Double) = FieldFrame(grid, t, false).let { it.index to it.k }
        assertEquals(0 to 0.0, at(0.0))
        assertEquals(0 to 0.0, at(6.5))
        assertEquals(0, at(7.75).first)
        assertNear(0.5, at(7.75).second)
        assertEquals(1 to 0.0, at(9.0))
        assertEquals(2 to 0.0, at(18.0))
        assertEquals(0 to 0.0, at(27.0))
    }

    // яркость точки: orb 9.0 (k = 0), знак 1.0, волны 19.5, перетекания 7.75 / 16 / 25

    private fun valueAt(w: Double, h: Double, t: Double, playing: Boolean, col: Int, row: Int, logoMask: Float): Double {
        val grid = FieldGrid(w, h, 8.0)
        val logo = FloatArray(grid.cols * grid.rows).also { it[row * grid.cols + col] = logoMask }
        return FieldFrame(grid, t, playing).value(col, row, logo)
    }

    @Test
    fun `orb value matches the formula`() {
        assertNear(0.6851051747118514, valueAt(96.0, 96.0, 9.0, false, 6, 6, 1f))
        assertNear(0.4943369527046478, valueAt(96.0, 96.0, 10.0, false, 4, 7, 1f))
    }

    @Test
    fun `logo value uses mask and sheen, playing adds the ripple`() {
        assertNear(0.4727740793265771, valueAt(200.0, 96.0, 1.0, false, 12, 6, 0.75f))
        assertNear(0.4286110110283061, valueAt(200.0, 96.0, 1.0, true, 12, 6, 0.75f))
    }

    @Test
    fun `waves value matches the formula`() {
        assertNear(0.9820732928085789, valueAt(200.0, 96.0, 19.5, false, 12, 5, 1f))
        assertNear(0.6226318907703355, valueAt(200.0, 96.0, 19.5, true, 14, 6, 1f))
    }

    @Test
    fun `morph blends current and next shape`() {
        assertNear(0.5000804685627048, valueAt(200.0, 96.0, 7.75, false, 12, 6, 0.5f), "знак → шар")
        assertNear(0.7265320099606619, valueAt(200.0, 96.0, 16.0, false, 10, 6, 0.9f), "шар → волны")
        assertNear(0.9100415465557804, valueAt(200.0, 96.0, 25.0, false, 12, 6, 0.6f), "волны → знак")
    }

    @Test
    fun `logo shape is empty where the mask is empty`() {
        assertEquals(0.0, valueAt(200.0, 96.0, 1.0, false, 12, 6, 0f))
    }

    @Test
    fun `edges dissolve`() {
        val grid = FieldGrid(200.0, 96.0, 8.0)
        val frame = FieldFrame(grid, 9.0, false)
        val logo = FloatArray(0)
        assertTrue(frame.value(0, 6, logo) < 1e-3)
        assertTrue(frame.value(12, 0, logo) < 1e-3)
    }

    // течение: таблицы против формулы-образца

    @Test
    fun `drift tables match the reference formula`() {
        val grid = FieldGrid(200.0, 96.0, 8.0)
        for (t in listOf(0.0, 2.0, 1234.5, 7.8e8)) {
            val frame = FieldFrame(grid, t, false)
            for ((col, row) in listOf(0 to 0, 3 to 5, 20 to 11, 24 to 11)) {
                val (dx, dy, scale) = SonarFieldMath.drift(col, row, t)
                assertNear(dx, frame.driftDx(col, row), "dx t=$t $col,$row")
                assertNear(dy, frame.driftDy(col, row), "dy t=$t $col,$row")
                assertNear(scale, frame.driftScale(col, row), "scale t=$t $col,$row")
            }
        }
    }

    @Test
    fun `drift matches hand computed values`() {
        val (dx, dy, scale) = SonarFieldMath.drift(3, 5, 2.0)
        assertNear(-0.6771986282421353, dx)
        assertNear(-0.7442833690589984, dy)
        assertNear(0.9263660182372779, scale)
        val far = SonarFieldMath.drift(20, 11, 1234.5)
        assertNear(-0.9716028141803367, far.first)
        assertNear(0.7932454467440397, far.second)
        assertNear(0.8375875591370325, far.third)
    }

    // касание

    private fun play(kind: Int, cx: Double, cy: Double, t: Double): Triple<Double, Double, Double> {
        val fx = DotFx()
        SonarFieldMath.play(FieldPoke(50.0, 40.0, 10.0, kind), cx, cy, t, fx)
        return Triple(fx.dx, fx.dy, fx.scale)
    }

    private fun assertFx(expected: Triple<Double, Double, Double>, actual: Triple<Double, Double, Double>, message: String) {
        assertNear(expected.first, actual.first, "$message dx")
        assertNear(expected.second, actual.second, "$message dy")
        assertNear(expected.third, actual.third, "$message scale")
    }

    @Test
    fun `poke effects match hand computed values`() {
        assertFx(Triple(1.8343614355562388, 0.0, 1.045859035888906), play(0, 80.0, 40.0, 10.3), "разлёт далеко")
        assertFx(Triple(2.7605888872681166, 3.6807851830241556, 1.1150245369695049), play(0, 53.0, 44.0, 10.2), "разлёт близко")
        assertFx(Triple(-0.3331648642278253, 4.458575223870691, 1.0745858964705526), play(1, 80.0, 40.0, 10.3), "вихрь далеко")
        assertFx(Triple(-0.90355584187623, 0.5392644659535666, 1.1054196412769814), play(1, 53.0, 44.0, 10.2), "вихрь близко")
        assertFx(Triple(0.0, -2.5484327051240134, 1.1146794717305806), play(2, 80.0, 40.0, 10.3), "подскок далеко")
        assertFx(Triple(0.0, -4.045686363454028, 1.1820558863554314), play(2, 53.0, 44.0, 10.2), "подскок близко")
    }

    @Test
    fun `poke does nothing before the wave front arrives, after its life, or in the future`() {
        assertFx(Triple(0.0, 0.0, 1.0), play(0, 80.0, 40.0, 10.01), "фронт не дошёл (30 dp / 420 dp/с ≈ 0.07 с)")
        assertFx(Triple(0.0, 0.0, 1.0), play(0, 53.0, 44.0, 11.3), "жизнь кончилась")
        assertFx(Triple(0.0, 0.0, 1.0), play(1, 53.0, 44.0, 9.9), "касание ещё не случилось")
    }

    @Test
    fun `play resets the shared output each call`() {
        val fx = DotFx()
        SonarFieldMath.play(FieldPoke(50.0, 40.0, 10.0, 0), 53.0, 44.0, 10.2, fx)
        assertTrue(fx.dx != 0.0)
        SonarFieldMath.play(FieldPoke(50.0, 40.0, 10.0, 0), 53.0, 44.0, 99.0, fx)
        assertEquals(0.0, fx.dx)
        assertEquals(1.0, fx.scale)
    }

    @Test
    fun `new poke drops expired ones and keeps at most four`() {
        var pokes = emptyList<FieldPoke>()
        for (i in 0 until 6) pokes = SonarFieldMath.addPoke(FieldPoke(0.0, 0.0, 10.0 + i * 0.1, i % 3), pokes, 10.0 + i * 0.1)
        assertEquals((2..5).map { 10.0 + it * 0.1 }, pokes.map { it.time })
        val later = SonarFieldMath.addPoke(FieldPoke(1.0, 1.0, 20.0), pokes, 20.0)
        assertEquals(1, later.size)
    }

    // частота кадров

    @Test
    fun `visible frame interval is 30 calm, 60 poking, 15 on saver`() {
        assertNear(1.0 / 30, SonarFieldMath.frameInterval(poking = false, lowPower = false))
        assertNear(1.0 / 60, SonarFieldMath.frameInterval(poking = true, lowPower = false))
        assertNear(1.0 / 15, SonarFieldMath.frameInterval(poking = true, lowPower = true))
    }

    @Test
    fun `frame clock requires visible tab, foreground, focused window and motion allowed`() {
        val states = listOf(false, true)
        for (tab in states) for (app in states) for (window in states) for (scale in listOf(0f, 0.5f, 1f)) {
            assertEquals(tab && app && window && scale != 0f, SonarFieldMath.canAnimate(tab, app, window, scale))
        }
    }

    // маска знака

    @Test
    fun `blur softens a single hit with border weights`() {
        val mask = FloatArray(9).also { it[4] = 1f }
        val blurred = SonarFieldMath.blurMask(mask, 3, 3)
        assertEquals(0.4166667f, blurred[4], 1e-6f)
        assertEquals(0.17857143f, blurred[0], 1e-6f)
        assertEquals(0.1388889f, blurred[1], 1e-6f)
    }

    @Test
    fun `blur clamps to one and handles empty grid`() {
        val full = SonarFieldMath.blurMask(FloatArray(25) { 1f }, 5, 5)
        assertEquals(1f, full[12])
        assertEquals(0, SonarFieldMath.blurMask(FloatArray(0), 0, 0).size)
    }
}
