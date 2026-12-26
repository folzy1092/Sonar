package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import org.junit.Test

class OpacityStepsTest {
    @Test fun sliderHasTwentyStopsAndKeepsOldValuesUntilEdited() {
        val legacy = PlayerSurfaceSpec.read("glass", 37)
        assertEquals(37, legacy.opacity)
        val stops = PlayerSurfaceSpec.OPACITY_STOPS
        assertEquals(35, stops[legacy.opacityIndex])
        for ((index, percent) in stops.withIndex()) {
            assertEquals(index, PlayerSurfaceSpec.read("glass", percent).opacityIndex)
        }
        assertEquals((5..100 step 5).toList(), stops)
    }
}
