package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.assertNull
import org.junit.Test

class ErrorToShowTest {
    @Test
    fun positionTicksDoNotEmitErrorWorkButResetAllowsSameErrorAgain() = runTest {
        val ticks = (0 until 120).map { PlaybackState(positionMs = it * 500L) }
        val error = PlaybackState(error = "Ошибка")
        val sequence = ticks + listOf(error, error.copy(positionMs = 60_500), PlaybackState(), error)
        assertEquals(124, sequence.size)
        assertEquals(listOf(null, "Ошибка", null, "Ошибка"), sequence.asFlow().playbackErrors().toList())
    }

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
