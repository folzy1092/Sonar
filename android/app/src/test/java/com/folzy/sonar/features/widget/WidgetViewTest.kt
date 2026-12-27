package com.folzy.sonar.features.widget

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.RoomCommand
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
    fun widgetOnlyStartsPresentAndAvailableOccurrencesEvenForAColdOfflineLaunch() {
        val unavailable = track.copy(ref = "sc:1", available = false)
        val removed = track.copy(ref = "sc:2")
        val stale = track.copy(ref = "sc:3")
        val valid = track.copy(ref = "sc:4")
        val all = listOf(unavailable, removed, stale, valid, valid)
        assertEquals(listOf(valid, valid), widgetTracks(all, true, { it == removed.ref }) { it != stale.ref })
        assertEquals(listOf(stale, valid, valid), widgetTracks(all, false, { it == removed.ref }) { error("disk") })
        assertTrue(widgetTracks(all, true, { false }) { false }.isEmpty())
    }

    @Test
    fun duplicateOrRestoredOccurrenceRequiresFreshActionsEvenWithIdenticalMetadata() {
        val old = PlaybackState(current = track, timelineEpoch = 1, queueLayoutEpoch = 10)
        val view = WidgetView.from(old)
        assertFalse(view == WidgetView.from(old.copy(timelineEpoch = 2)))
        assertFalse(view == WidgetView.from(old.copy(queueLayoutEpoch = 11)))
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

    @Test
    fun controlHasNoPrivateDataAndOnlyBelongsToTheRenderedSessionAndOccurrence() {
        val current = PlaybackState(current = track, queue = listOf(track, track), timelineEpoch = 3, queueLayoutEpoch = 4,
            accountGeneration = 2)
        val ticket = WidgetView.from(current).actionKey
        for (text in listOf(track.ref, track.title, track.artist, track.coverUrl!!)) assertFalse(text in ticket)
        for (command in WidgetCommand.entries) {
            assertNull(command.select(current, null, false) { true })
            assertNull(command.select(current, "old/$ticket", false) { true })
            for (changed in listOf(current.copy(accountGeneration = 3), current.copy(timelineEpoch = 7),
                current.copy(queueLayoutEpoch = 5), current.copy(pos = 1), current.copy(isPlaying = true), current.copy(isRecap = true))) {
                assertNull(command.select(changed, ticket, false) { true })
            }
        }
        assertEquals(RoomCommand.Toggle, WidgetCommand.Toggle.select(current, ticket, false) { false })
        assertEquals(RoomCommand.Next, WidgetCommand.Next.select(current, ticket, false) { false })
    }

    @Test
    fun offlineNeverStartsACloudOnlyOrUnavailableItemButKeepsPause() {
        val saved = track.copy(ref = "sc:2")
        val state = PlaybackState(current = track, queue = listOf(track, saved))
        fun apply(command: WidgetCommand, current: PlaybackState) =
            command.select(current, WidgetView.from(current).actionKey, true) { it == saved.ref }
        assertNull(WidgetCommand.Next.select(state, WidgetView.from(state).actionKey, false, setOf(saved.ref)) { true })
        assertNull(apply(WidgetCommand.Toggle, state))
        assertEquals(RoomCommand.Toggle, apply(WidgetCommand.Toggle, state.copy(isPlaying = true)))
        assertEquals(RoomCommand.Next, apply(WidgetCommand.Next, state))
        assertNull(apply(WidgetCommand.Next, state.copy(queue = listOf(track, saved.copy(available = false)))))
        val second = state.copy(current = saved, pos = 1)
        assertNull(apply(WidgetCommand.Previous, second))
        assertEquals(RoomCommand.Previous, apply(WidgetCommand.Previous, second.copy(positionMs = 8_000)))
    }
}
