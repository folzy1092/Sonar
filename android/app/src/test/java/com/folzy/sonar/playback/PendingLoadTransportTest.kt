package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class PendingLoadTransportTest {
    @Test fun failedSharedLinkRestoresPreviousQueueWithoutUndoingPauseOrStartingAnIdleQueue() {
        val intent = PendingLoadTransport()
        intent.begin(true, 0)
        assertTrue(intent.resumePrevious(wasPlaying = true, loading = true, decoderWantsPlay = false))
        assertFalse(intent.resumePrevious(wasPlaying = false, loading = true, decoderWantsPlay = true))
        intent.wantsPlay = false
        assertFalse(intent.resumePrevious(wasPlaying = true, loading = true, decoderWantsPlay = true))
        intent.begin(true, 0)
        assertFalse(intent.resumePrevious(wasPlaying = true, loading = false, decoderWantsPlay = false))
    }

    @Test fun delayedResolverKeepsLatestSeekAndUserPause() {
        val intent = PendingLoadTransport()
        intent.begin(true, 3_000)
        intent.seek(9_000)
        intent.wantsPlay = false
        intent.seek(42_000)
        assertEquals(42_000L, intent.positionMs)
        assertFalse(intent.playAfterFailure(loading = true, decoderWantsPlay = true))
    }

    @Test fun failureKeepsTransportButNotPositionAcrossDifferentTracks() {
        for (play in listOf(false, true)) {
            val intent = PendingLoadTransport()
            intent.begin(true, 1_000)
            intent.wantsPlay = play
            intent.seek(42_000)
            val autoplay = intent.playAfterFailure(loading = true, decoderWantsPlay = !play)
            intent.begin(autoplay, 0)
            assertEquals(play, intent.wantsPlay)
            assertEquals(0L, intent.positionMs)
        }
    }

    @Test fun installedDecoderUsesItsOwnLatestPlayIntent() {
        val intent = PendingLoadTransport()
        intent.begin(true, 0)
        assertFalse(intent.playAfterFailure(loading = false, decoderWantsPlay = false))
        intent.wantsPlay = false
        assertTrue(intent.playAfterFailure(loading = false, decoderWantsPlay = true))
    }

    @Test fun newLoadAndSignOutNeverInheritAnOlderPosition() {
        val intent = PendingLoadTransport()
        intent.begin(true, 10_000)
        intent.seek(42_000)
        intent.begin(true, 5_000)
        assertEquals(5_000L, intent.positionMs)
        intent.clear()
        assertFalse(intent.wantsPlay)
        assertEquals(0L, intent.positionMs)
        intent.begin(false, -1)
        assertEquals(0L, intent.positionMs)
    }
}
