package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class ErrorToShowTest {
    @Test
    fun noErrorShowsNothing() {
        assertNull(errorToShow(null, null))
        assertNull(errorToShow(null, "Не открылся"))
    }

    @Test
    fun newErrorIsShown() {
        assertEquals("Не открылся", errorToShow("Не открылся", null))
        assertEquals("Другая", errorToShow("Другая", "Не открылся"))
    }

    @Test
    fun alreadyShownErrorIsNotRepeated() {
        assertNull(errorToShow("Не открылся", "Не открылся"))
    }
}
