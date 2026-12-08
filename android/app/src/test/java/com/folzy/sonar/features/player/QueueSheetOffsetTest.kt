package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

// Номер строки «Далее» на момент команды: лямбды свайпа и меню переживают сдвиг строк.
class QueueSheetOffsetTest {
    @Test
    fun `keeps hint when row is still there`() {
        assertEquals(1, upcomingOffset(listOf("b", "c", "d"), "c", hint = 1))
    }

    @Test
    fun `finds the row after neighbours were removed`() {
        // было [A,B,C,D]; убрали A, потом B — у C номер стал 0, а лямбда помнит 2
        assertEquals(0, upcomingOffset(listOf("c", "d"), "c", hint = 2))
    }

    @Test
    fun `returns null when the track is gone`() {
        assertNull(upcomingOffset(listOf("c", "d"), "b", hint = 0))
    }

    @Test
    fun `picks the duplicate nearest to the hint`() {
        assertEquals(0, upcomingOffset(listOf("x", "y", "z", "x"), "x", hint = 1))
        assertEquals(3, upcomingOffset(listOf("x", "y", "z", "x"), "x", hint = 4))
    }
}
