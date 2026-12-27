package com.folzy.sonar.features.home

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class HomeGridLayoutTest {
    @Test fun portraitAndLargeTextNeverSplitAChartColumn() {
        for (minWidth in listOf(222f, 260f, 380f)) {
            for (width in 240..960) {
                val cols = chartColumnsPerRow(width.toFloat(), 16f, minWidth, 3)
                val cell = (width - 16f * (cols - 1)) / cols
                assertTrue(cols in 1..3)
                assertTrue(cols == 1 || cell >= minWidth)
                assertTrue(cols == 3 || (width - 16f * cols) / (cols + 1) < minWidth)
            }
        }
        // Видимые 320dp с полями 20dp, все три категории остаются в сетке.
        assertEquals(1, chartColumnsPerRow(280f, 16f, 222f, 3))
    }

    @Test fun twoThreeAndMissingChartGroupsUseOnlyWholeCells() {
        assertEquals(1, chartColumnsPerRow(459f, 16f, 222f, 3))
        assertEquals(2, chartColumnsPerRow(460f, 16f, 222f, 3))
        assertEquals(2, chartColumnsPerRow(697f, 16f, 222f, 3))
        assertEquals(3, chartColumnsPerRow(698f, 16f, 222f, 3))
        assertEquals(1, chartColumnsPerRow(960f, 16f, 222f, 1))
        assertEquals(2, chartColumnsPerRow(960f, 16f, 222f, 2))
    }

    @Test fun modeGridUsesMeasuredLocalizedLabelAndFontNotDeviceModel() {
        // 12 + 12 padding, 20 icon, 8 gap, 6 reserve: 58dp not available for the title.
        assertEquals(2, waveTileColumns(330f, 12f, 58f, 100f))
        assertEquals(1, waveTileColumns(330f, 12f, 58f, 102f))
        assertEquals(1, waveTileColumns(330f, 12f, 58f, 185f))
        assertEquals(2, waveTileColumns(560f, 12f, 58f, 185f))
        assertEquals(1, waveTileColumns(0f, 12f, 58f, 0f))
    }
}
