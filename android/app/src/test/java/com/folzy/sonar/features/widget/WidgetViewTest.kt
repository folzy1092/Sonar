package com.folzy.sonar.features.widget

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.shortcuts.PlayTarget
import com.folzy.sonar.playback.PlaybackState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class WidgetViewTest {
    private val track = Track(ref = "sc:1", title = "Песня", artist = "Исполнитель", coverUrl = "https://x/y.jpg")

    @Test
    fun `ничего не играет - виджет спит, кнопок управления нет`() {
        val view = WidgetView.from(PlaybackState())
        assertNull(view.title)
        assertFalse(view.hasControls)
        assertFalse(view.isPlaying)
    }

    @Test
    fun `играет трек - название, исполнитель, обложка и кнопки`() {
        val view = WidgetView.from(PlaybackState(current = track, isPlaying = true))
        assertEquals(WidgetView("Песня", "Исполнитель", "https://x/y.jpg", isPlaying = true), view)
        assertTrue(view.hasControls)
    }

    @Test
    fun `пауза - тот же трек, но не играет`() {
        assertFalse(WidgetView.from(PlaybackState(current = track, isPlaying = false)).isPlaying)
    }

    @Test
    fun `пустая обложка - без обложки`() {
        assertNull(WidgetView.from(PlaybackState(current = track.copy(coverUrl = " "))).coverUrl)
    }

    @Test
    fun `трек итогов в виджет не попадает`() {
        assertNull(WidgetView.from(PlaybackState(current = track, isPlaying = true, isRecap = true)).title)
    }

    @Test
    fun `позиция и очередь вид не меняют - виджет не перерисовывается каждую секунду`() {
        val a = WidgetView.from(PlaybackState(current = track, isPlaying = true, positionMs = 1_000))
        val b = WidgetView.from(PlaybackState(current = track, isPlaying = true, positionMs = 2_000, queue = listOf(track)))
        assertEquals(a, b)
    }

    @Test
    fun `кнопки запуска - Любимые, Sonar Mix, Капсула дня`() {
        assertEquals(listOf(PlayTarget.Liked, PlayTarget.Wave, PlayTarget.Capsule), WidgetView.launchButtons)
    }

    @Test
    fun `команды работают, только пока есть трек`() {
        val idle = WidgetView()
        val playing = WidgetView(title = "x")
        for (command in WidgetCommand.entries) {
            assertFalse(command.applicable(idle))
            assertTrue(command.applicable(playing))
        }
    }
}
