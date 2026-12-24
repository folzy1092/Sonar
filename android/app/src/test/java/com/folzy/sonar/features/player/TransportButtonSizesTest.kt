package com.folzy.sonar.features.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportButtonSizesTest {
    @Test
    fun fullSizePlayerRetainsOriginalHierarchy() {
        assertEquals(TransportButtonSizes(56f, 72f), transportButtonSizes(328f))
    }

    @Test
    fun compactRowsReserveIndependentMinimumTargets() {
        for (width in listOf(240f, 248f, 256f, 272f, 279f, 280f, 288f, 320f)) {
            val size = transportButtonSizes(width)
            assertTrue(size.middle >= 48f)
            assertTrue(size.play >= 48f)
            assertTrue("Targets fit at width $width", 96f + size.middle * 2f + size.play <= width)
        }
    }
}
