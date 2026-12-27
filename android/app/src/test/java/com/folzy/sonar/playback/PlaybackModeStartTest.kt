package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class PlaybackModeStartTest {
    @Test
    fun pauseOnlyRejectsLateRequestThatWouldStartAnotherRecording() {
        val arbiter = PlaybackModeStart()
        val ticket = arbiter.begin {}
        assertTrue(arbiter.owns(ticket, startsAudio = true))
        arbiter.pause()
        assertFalse(arbiter.owns(ticket, startsAudio = true))
        assertTrue(arbiter.owns(ticket, startsAudio = false))
        val next = arbiter.begin {}
        assertTrue(arbiter.owns(next, startsAudio = true))
        assertFalse(arbiter.owns(ticket))
    }

    @Test
    fun permanentFocusLossAndNoisyRouteBlockPendingStartButInternalPausesDoNot() {
        val focus = androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
        val noisy = androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
        for (reason in listOf(focus, noisy)) {
            assertTrue(TransportInterruption.blocksAutoplay(false, reason))
            assertFalse(TransportInterruption.blocksAutoplay(true, reason))
        }
        assertFalse(TransportInterruption.blocksAutoplay(false,
            androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST))
    }

    @Test
    fun newerMixRejectsLateTempoResultEvenWhileMixStillLoading() {
        val arbiter = PlaybackModeStart()
        val queue = mutableListOf("old")
        lateinit var tempo: PlaybackModeStart.Ticket
        var cancellations = 0
        tempo = arbiter.begin {
            cancellations += 1
            arbiter.finish(tempo)
        }

        val mix = arbiter.begin {}
        if (arbiter.owns(tempo)) queue[0] = "tempo"
        assertEquals(listOf("old"), queue)
        assertEquals(1, cancellations)
        assertTrue(arbiter.owns(mix))
        if (arbiter.owns(mix)) queue[0] = "mix"
        assertEquals(listOf("mix"), queue)
    }

    @Test
    fun deferredMixCommandDoesNotStartAfterTempoClick() {
        val arbiter = PlaybackModeStart()
        val mix = arbiter.begin {}
        val tempo = arbiter.begin {}

        assertFalse(arbiter.owns(mix))
        arbiter.finish(mix)
        assertTrue(arbiter.owns(tempo))
        arbiter.finish(tempo)
        assertFalse(arbiter.owns(tempo))
    }

    @Test
    fun completedRequestIsNotCancelledByLaterRequest() {
        val arbiter = PlaybackModeStart()
        val mix = arbiter.begin { error("уже законченный старт не отменяется") }
        arbiter.finish(mix)
        assertTrue(arbiter.owns(arbiter.begin {}))
    }
}
