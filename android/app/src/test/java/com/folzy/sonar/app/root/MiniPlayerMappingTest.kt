package com.folzy.sonar.app.root

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class MiniPlayerMappingTest {
    private val track = Track(ref = "sc:1", title = "Название", artist = "Исполнитель", coverUrl = "https://x/c.jpg")

    @Test
    fun noTrackMeansNoMiniPlayer() {
        assertNull(miniPlayerState(PlaybackState(), emptySet()))
    }

    @Test
    fun copiesTrackFields() {
        val mini = miniPlayerState(PlaybackState(current = track, isPlaying = true), emptySet())!!
        assertEquals("Название", mini.title)
        assertEquals("Исполнитель", mini.artist)
        assertEquals("https://x/c.jpg", mini.coverUrl)
        assertTrue(mini.isPlaying)
    }

    @Test
    fun progressIsZeroWhenDurationUnknown() {
        val mini = miniPlayerState(PlaybackState(current = track, positionMs = 5_000, durationMs = 0), emptySet())!!
        assertEquals(0f, mini.progress())
    }

    @Test
    fun progressIsFractionOfDuration() {
        val mini = miniPlayerState(PlaybackState(current = track, positionMs = 30_000, durationMs = 120_000), emptySet())!!
        assertEquals(0.25f, mini.progress())
    }

    @Test
    fun progressIsClampedToOne() {
        val mini = miniPlayerState(PlaybackState(current = track, positionMs = 200_000, durationMs = 100_000), emptySet())!!
        assertEquals(1f, mini.progress())
    }

    @Test
    fun likedComesFromLikedRefs() {
        val playback = PlaybackState(current = track)
        assertTrue(miniPlayerState(playback, setOf("sc:1"))!!.isLiked)
        assertFalse(miniPlayerState(playback, setOf("sc:2"))!!.isLiked)
    }
}
