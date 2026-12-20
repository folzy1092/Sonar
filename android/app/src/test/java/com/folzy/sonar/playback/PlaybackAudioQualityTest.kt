package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class PlaybackAudioQualityTest {
    @Test
    fun formatsOnlyTheActiveDecoderAndOnlyKnownAverageRate() {
        assertEquals("AAC 160", PlaybackAudioQuality.label("sc:1", "sc:1", false, "audio/mp4a-latm", 160_000))
        assertEquals("FLAC", PlaybackAudioQuality.label("ym:1", "ym:1", false, "audio/flac", -1))
        assertEquals("Opus", PlaybackAudioQuality.label("yt:1", "yt:1", false, "audio/opus", null))
    }

    @Test
    fun noBadgeForMismatchedUnloadedOrUnknownStream() {
        assertNull(PlaybackAudioQuality.label("sc:1", "sc:2", false, "audio/mpeg", 128_000))
        assertNull(PlaybackAudioQuality.label("sc:1", "sc:1", true, "audio/mpeg", 128_000))
        assertNull(PlaybackAudioQuality.label("sc:1", "sc:1", false, "application/x-mpegURL", 128_000))
        assertNull(PlaybackAudioQuality.label("sc:1", "sc:1", false, null, 128_000))
        assertNull(PlaybackAudioQuality.label(null, null, false, "audio/flac", -1))
    }
}
