package com.folzy.sonar.features.stats

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import kotlin.test.assertEquals
import org.junit.Test

// Как приложение понимает, что трек итогов пошёл (`RecapMusicSession.waitStarted` на iPhone).
class RecapMusicSessionTest {
    private val top = Track(ref = "sc:top", title = "t", artist = "a")

    private fun state(current: Track? = top, recap: Boolean = true, playing: Boolean = false, loading: Boolean = false, failed: String? = null) =
        PlaybackState(current = current, isPlaying = playing, isLoading = loading, isRecap = recap, failedRef = failed)

    @Test
    fun waitsWhileCommandHasNotReachedThePlayer() {
        assertEquals(RecapStart.Waiting, recapStartVerdict(PlaybackState(), "sc:top", seen = false))
        assertEquals(RecapStart.Waiting, recapStartVerdict(state(recap = false), "sc:top", seen = false))
    }

    @Test
    fun waitsWhileTrackIsStillLoading() {
        assertEquals(RecapStart.Waiting, recapStartVerdict(state(playing = true, loading = true), "sc:top", seen = true))
    }

    @Test
    fun startedWhenRecapTrackPlays() {
        assertEquals(RecapStart.Started, recapStartVerdict(state(playing = true), "sc:top", seen = false))
    }

    @Test
    fun failedWhenPlayerStoppedOnThisTrack() {
        assertEquals(RecapStart.Failed, recapStartVerdict(state(failed = "sc:top"), "sc:top", seen = true))
    }

    @Test
    fun takenOverWhenRecapEndedAfterBeingSeen() {
        assertEquals(RecapStart.TakenOver, recapStartVerdict(state(recap = false), "sc:top", seen = true))
        val other = Track(ref = "sc:own", title = "o", artist = "a")
        assertEquals(RecapStart.TakenOver, recapStartVerdict(state(current = other, recap = false), "sc:top", seen = true))
    }
}
