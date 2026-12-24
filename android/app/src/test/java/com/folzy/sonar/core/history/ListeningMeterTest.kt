package com.folzy.sonar.core.history

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/** `listened(at:)` и `finishPlay` из `PlaybackEngine.swift`: что засчитывается прослушиванием и как копится время. */
class ListeningMeterTest {
    private val track = makeTrack("sc:1", "A", durationMs = 200_000)
    private val meter = ListeningMeter()

    /** Играем с [from] до [to] тиками по 500 мс; возвращает, сколько раз порог сработал. */
    private fun play(track: com.folzy.sonar.core.model.Track, from: Long, to: Long, playing: Boolean = true): Int {
        var fired = 0
        var position = from
        while (position <= to) {
            if (meter.tick(track, position, playing)) fired += 1
            position += 500
        }
        return fired
    }

    @Test
    fun countsOnceAfterThirtySeconds() {
        assertEquals(0, play(track, 0, 29_000))
        assertEquals(1, play(track, 29_500, 100_000))
    }

    @Test
    fun shortTrackCountsAtHalf() {
        val short = makeTrack("sc:2", "A", durationMs = 40_000)

        assertEquals(1, play(short, 0, 40_000))
    }

    @Test
    fun unknownDurationUsesPlayerHint() {
        val noDuration = makeTrack("sc:3", "A", durationMs = 0)
        var fired = false
        for (position in 0L..20_000L step 500) fired = meter.tick(noDuration, position, true, durationHintMs = 40_000) || fired

        assertTrue(fired)
    }

    @Test
    fun seekIsNotListened() {
        play(track, 0, 10_000)
        play(track, 100_000, 100_500) // перемотка вперёд на 90 с
        val done = meter.finish()

        assertEquals(10_500, done?.listenedMs)
    }

    @Test
    fun rewindIsNotListened() {
        play(track, 50_000, 55_000)
        meter.tick(track, 10_000, true)
        meter.tick(track, 10_500, true)

        assertEquals(5_500, meter.finish()?.listenedMs)
    }

    @Test
    fun pausedTicksDoNotCount() {
        play(track, 0, 5_000)
        play(track, 5_000, 20_000, playing = false)

        assertEquals(5_000, meter.finish()?.listenedMs)
    }

    @Test
    fun finishReturnsTrackAndResets() {
        play(track, 0, 4_000)
        val done = meter.finish()

        assertEquals("sc:1", done?.track?.ref)
        assertNull(meter.finish())
    }

    @Test
    fun nothingListenedMeansNoEnd() {
        assertNull(meter.finish())
        meter.tick(track, 0, true)

        assertNull(meter.finish())
    }

    @Test
    fun otherTrackStartsFreshCount() {
        play(track, 0, 20_000)
        val other = makeTrack("sc:9", "B")
        play(other, 0, 2_000)

        assertEquals(2_000, meter.finish()?.listenedMs)
    }

    @Test
    fun countsAgainAfterFinish() {
        assertEquals(1, play(track, 0, 40_000))
        meter.finish()

        assertEquals(1, play(track, 0, 40_000))
    }

    @Test
    fun noFireWhenNotPlaying() {
        assertFalse(meter.tick(track, 0, false))
    }

    @Test
    fun beginContinuesCountFromCarriedTime() {
        assertFalse(meter.begin(track, listenedMs = 10_000, positionMs = 10_000))
        play(track, 10_500, 12_000)

        assertEquals(12_000, meter.finish()?.listenedMs)
    }

    @Test
    fun beginAboveThresholdFiresOnceOnly() {
        assertTrue(meter.begin(track, listenedMs = 31_000, positionMs = 31_000))

        assertEquals(0, play(track, 31_500, 60_000))
    }

    @Test
    fun beginBelowThresholdStillFiresWhenCrossed() {
        meter.begin(track, listenedMs = 28_000, positionMs = 28_000)

        assertEquals(1, play(track, 28_500, 40_000))
    }

    @Test
    fun finishAfterBeginReturnsSum() {
        meter.begin(track, listenedMs = 10_000, positionMs = 10_000)
        play(track, 10_500, 13_000)
        val done = meter.finish()

        assertEquals("sc:1", done?.track?.ref)
        assertEquals(13_000, done?.listenedMs)
    }

    @Test
    fun finishRightAfterBeginReturnsCarriedTime() {
        meter.begin(track, listenedMs = 6_000, positionMs = 6_000)

        assertEquals(6_000, meter.finish()?.listenedMs)
    }
}

class ListeningRecorderTest {
    private lateinit var dir: java.io.File
    private val clock = 1_000_000_000_000L
    private val track = makeTrack("sc:1", "A", durationMs = 200_000)

    @Before
    fun setUp() {
        dir = tempDir()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun recorder(liked: Boolean = false, disliked: Boolean = false): Pair<ListeningRecorder, PlayHistory> {
        val log = PlayLog(java.io.File(dir, "plays.json"), writer = directWriter)
        val history = PlayHistory(java.io.File(dir, "history.json"), now = { clock }, writer = directWriter, log = log)
        return ListeningRecorder(history, { liked }, { disliked }) to history
    }

    private fun ListeningRecorder.playTo(positionMs: Long) {
        var position = 0L
        while (position <= positionMs) {
            tick(track, position, true)
            position += 500
        }
    }

    @Test
    fun playIsRecordedAtThresholdOnly() {
        val (recorder, history) = recorder()
        recorder.playTo(29_000)
        assertTrue(history.signals.isEmpty())

        recorder.playTo(31_000)
        assertEquals(listOf(PlaySignal.Kind.Play), history.signals.map { it.kind })
        assertEquals(listOf("sc:1"), history.recent.value.map { it.ref })
    }

    @Test
    fun failureThenNextAndRetryCannotReuseOldListening() {
        val (recorder, history) = recorder()
        recorder.playTo(10_000)
        recorder.discardFailure()
        assertNull(recorder.end(manualSkip = true))
        assertEquals(0, history.signals.size)
        recorder.playTo(5_000)
        assertEquals(5_000, recorder.endWithListened(manualSkip = true)?.listenedMs)
    }

    @Test
    fun earlyManualSkipWritesSkipAndReturnsReward() {
        val (recorder, history) = recorder()
        recorder.playTo(10_000)

        assertEquals(-1.0, recorder.end(manualSkip = true))
        assertEquals(listOf(PlaySignal.Kind.Skip), history.signals.map { it.kind })
    }

    @Test
    fun listenedToTheEndWritesPlayAndFinish() {
        val (recorder, history) = recorder()
        recorder.playTo(170_000)

        assertEquals(1.0, recorder.end(manualSkip = false))
        assertEquals(listOf(PlaySignal.Kind.Play, PlaySignal.Kind.Finish), history.signals.map { it.kind })
    }

    @Test
    fun likeAndDislikeChangeRewardButNotSignals() {
        val (liked, likedHistory) = recorder(liked = true)
        liked.playTo(10_000)
        assertEquals(1.5, liked.end(manualSkip = true))
        assertEquals(listOf(PlaySignal.Kind.Skip), likedHistory.signals.map { it.kind })

        val (disliked, _) = recorder(disliked = true)
        disliked.playTo(10_000)
        assertEquals(-2.0, disliked.end(manualSkip = true))
    }

    @Test
    fun endWithoutListeningIsNull() {
        val (recorder, history) = recorder()

        assertNull(recorder.end(manualSkip = true))
        assertTrue(history.signals.isEmpty())
    }

    @Test
    fun beginAboveThresholdRecordsPlayOnce() {
        val (recorder, history) = recorder()
        recorder.begin(track, listenedMs = 31_000, positionMs = 31_000)
        var position = 31_500L
        while (position <= 40_000) {
            recorder.tick(track, position, true)
            position += 500
        }

        assertEquals(listOf(PlaySignal.Kind.Play), history.signals.map { it.kind })
    }

    @Test
    fun beginBelowThresholdWritesNothingUntilCrossed() {
        val (recorder, history) = recorder()
        recorder.begin(track, listenedMs = 10_000, positionMs = 10_000)

        assertTrue(history.signals.isEmpty())
    }

    @Test
    fun endUpdatesLogTime() {
        val (recorder, history) = recorder()
        recorder.playTo(100_000)
        recorder.end(manualSkip = false)

        assertEquals(100_000, history.log?.rows?.first()?.ms)
    }
}
