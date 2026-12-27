package com.folzy.sonar.playback.waveform

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.AudioSignal
import com.folzy.sonar.playback.PlaybackState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WaveformCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val source = WaveformSource(11, 7, "sc:1", 1000)
    private val result = WaveformPeaks(floatArrayOf(0.3f), 1, 1)

    @Test fun onlyLocalActiveAudioStartsAnalysisAndPositionDoesNotInvalidateIt() {
        val signal = AudioSignal(true, null, null, null, false)
        val state = PlaybackState(current = Track(ref = source.ref, title = "a", artist = "b"), durationMs = 1000,
            audioSignal = signal, accountGeneration = source.owner, timelineEpoch = source.epoch)
        assertEquals(source, WaveformSource.from(state, true))
        assertEquals(source, WaveformSource.from(state.copy(positionMs = 530, isPlaying = true), true))
        assertNotEquals(source, WaveformSource.from(state.copy(timelineEpoch = 8), true))
        assertNotEquals(source, WaveformSource.from(state.copy(accountGeneration = 12), true))
        assertNull(WaveformSource.from(state, false))
        for (invalid in listOf(state.copy(isLoading = true), state.copy(current = null), state.copy(isRecap = true),
            state.copy(durationMs = 0), state.copy(durationMs = Long.MAX_VALUE), state.copy(audioSignal = null),
            state.copy(audioSignal = signal.copy(local = false)), state.copy(audioSignal = signal.copy(hls = true)))) {
            assertNull(WaveformSource.from(invalid, true))
        }
    }

    @Test fun concurrentRequestsShareResultButReplacingFileOrOwnerInvalidatesIt() = runBlocking {
        val file = temp.newFile().apply { writeText("a") }
        var calls = 0
        val cache = WaveformCache { _, _ -> calls++; delay(5); result }
        val first = async { cache.load(source, file) }
        val second = async { cache.load(source.copy(epoch = 8), file) }
        assertSame(result, first.await())
        assertSame(result, second.await())
        assertEquals(1, calls)
        file.appendText("x")
        assertSame(result, cache.load(source, file))
        assertSame(result, cache.load(source.copy(owner = 15), file))
        assertSame(result, cache.load(source.copy(owner = 15, durationMs = 1005), file))
        assertEquals(4, calls)
        file.delete()
        assertNull(cache.load(source, file))
        assertEquals(4, calls)
    }

    @Test fun failureAndReplacementDuringDecodeAreNotCached() = runBlocking {
        val file = temp.newFile().apply { writeText("x") }
        var calls = 0
        val cache = WaveformCache { current, _ ->
            when (++calls) {
                1 -> error("Нет декодера")
                2 -> current.appendText("y")
            }
            result
        }
        assertNull(cache.load(source, file))
        assertNull(cache.load(source, file))
        assertSame(result, cache.load(source, file))
        assertEquals(3, calls)
    }

    @Test fun changingTrackReleasesDecoderAndDoesNotReuseCancelledResult() = runBlocking {
        val file = temp.newFile().apply { writeText("x") }
        val started = CompletableDeferred<Unit>()
        val cache = WaveformCache { _, _ ->
            if (started.complete(Unit)) awaitCancellation()
            result
        }
        val load = async { cache.load(source, file) }
        started.await()
        load.cancelAndJoin()
        assertSame(result, cache.load(source.copy(epoch = 12), file))
    }

    @Test fun cacheBoundsNumberOfFilesAndRetainsRecentlyUsedOnes() = runBlocking {
        val files = List(13) { temp.newFile().apply { writeText("x") } }
        var calls = 0
        val cache = WaveformCache { _, _ -> calls++; result }
        for (file in files.take(12)) cache.load(source, file)
        cache.load(source, files[0])
        cache.load(source, files[12])
        cache.load(source, files[0])
        assertEquals(13, calls)
        cache.load(source, files[1])
        assertEquals(14, calls)
    }
}
