package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class PlaybackAudioQualityTest {
    @Test fun sourceAndDecoderHaveDistinctValues() {
        val local = AudioSignal(true, null, null, null, false)
        val unknown = local.decoded(-1, null, Float.NaN, false, false, false)
        assertEquals(null, unknown.sampleRate)
        assertEquals(null, unknown.container)
        assertEquals(null, unknown.rate)
        val remote = AudioSignal(false, com.folzy.sonar.core.model.ServiceID.Ym, 320, null, true)
            .decoded(44100, "audio/mp4; codecs=aac", 1.3f, false, true, true)
        assertEquals(44100, remote.sampleRate)
        assertEquals(320, remote.requestedKbps)
        assertEquals("MP4", remote.container)
        assertEquals(true, remote.eq && remote.blend && remote.hls)
    }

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
