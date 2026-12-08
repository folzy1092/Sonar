package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class DrumRulerLogicTest {
    // скорость: 0.5…2, шаг 0.01, 7 точек на шаг, среднее деление — каждые 5 шагов
    private val rate = DrumRulerGeometry(0.5, 2.0, 0.01, 7.0, 5)

    @Test
    fun snapsToStepAndRange() {
        assertEquals(1.23, rate.snapped(1.2349), 1e-9)
        assertEquals(2.0, rate.snapped(5.0))
        assertEquals(0.5, rate.snapped(0.0))
    }

    @Test
    fun dragRightLowersValueByOneStepPerSpacing() {
        val first = assertNotNull(rate.move(null, 1.0, 0.0))
        assertEquals(DrumRulerSession(1.0, 1.0), first.session)
        val moved = assertNotNull(rate.move(first.session, 1.0, 14.0))
        assertEquals(0.98, moved.session.current, 1e-9)
        val back = assertNotNull(rate.move(moved.session, 1.0, -21.0))
        assertEquals(1.03, back.session.current, 1e-9)
    }

    @Test
    fun noChangeWhileInsideOneStep() {
        val first = assertNotNull(rate.move(null, 1.0, 0.0))
        assertNull(rate.move(first.session, 1.0, 2.0))
    }

    @Test
    fun crossingMediumDivisionVibrates() {
        assertTrue(rate.crossedMedium(1.0, 1.05))
        assertTrue(rate.crossedMedium(1.04, 0.99))
        assertFalse(rate.crossedMedium(1.01, 1.04))
        assertTrue(rate.crossedMedium(0.9, 1.2))
        assertFalse(rate.crossedMedium(1.0, 1.0))
    }

    @Test
    fun commitGivesOneValueOrNothingWhenBackAtStart() {
        assertEquals(1.2, rate.commit(DrumRulerSession(1.0, 1.2)))
        assertNull(rate.commit(DrumRulerSession(1.0, 1.0)))
    }

    @Test
    fun dragStopsAtRangeEnds() {
        val far = assertNotNull(rate.move(null, 1.9, -700.0))
        assertEquals(2.0, far.session.current)
    }
}
