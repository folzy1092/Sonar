package com.folzy.sonar.core.blend

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BlendAnalysisDemandTest {
    @Test fun cancellationChecksReachFramesTempoAndLoudness() {
        val data = FloatArray(BlendAnalyzer.SAMPLE_RATE * 16)
        val frames = BlendFeatures.frames(data)
        fun check(block: (() -> Unit) -> Unit) {
            var count = 0
            assertFailsWith<CancellationException> {
                block { if (++count == 3) throw CancellationException() }
            }
            assertEquals(3, count)
        }
        check { BlendAnalyzer.analyze(data, "a", it) }
        check { BlendFeatures.frames(data, it) }
        check { BlendTempo.grid(frames, 0.0, 16000.0, it) }
        check { BlendLoudness.loudness(data, it) }
    }

    private val playback = BlendAnalysisOwner.Playback
    private val now = BlendAnalyzePriority.NOW

    @Test fun staleAReleasesItsDecoderBeforeAnotherAStarts() = runTest {
        val gate = CompletableDeferred<Unit>()
        val saved = mutableListOf<String>()
        var runs = 0
        val q = BlendAnalyzeQueue(BlendAnalyzeDeps(
            load = { emptyMap() },
            compute = { ref ->
                if (++runs == 1) withContext(NonCancellable) { gate.await() }
                BlendFixtures.an(ref, -10.0)
            },
            save = { saved.add(it.ref) },
        ), backgroundScope)
        val first = q.submit("a", now, playback)
        runCurrent()
        q.detach(setOf("a"), playback)
        val again = q.submit("a", now, playback)
        runCurrent()
        assertNull(first.await())
        assertEquals(1, runs)
        assertFalse(again.isCompleted)
        gate.complete(Unit)
        runCurrent()
        assertEquals("a", again.await()?.ref)
        assertEquals(2, runs)
        assertEquals(listOf("a"), saved)
    }

    @Test fun cancellationDuringStorageAndPowerSavingDoNotOverbookCpu() = runTest {
        val gate = CompletableDeferred<Unit>()
        val computed = mutableListOf<String>()
        val q = BlendAnalyzeQueue(BlendAnalyzeDeps(
            load = { withContext(NonCancellable) { gate.await() }; emptyMap() },
            compute = { ref -> computed.add(ref); BlendFixtures.an(ref, -10.0) },
            save = {},
        ), backgroundScope, concurrency = 10, limited = { true })
        assertFalse(q.beginPrefetch("a"))
        q.submit("a", now, playback)
        runCurrent()
        q.submit("b", now, playback)
        assertEquals(1, q.stats().running)
        assertEquals(1, q.stats().waiting)
        q.detach(setOf("a"), playback)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("b"), computed)
        assertEquals(0, q.stats().failed)
    }

    @Test fun stitchUsesOneSlotAndPreventsAnotherLoadOfTheSameTrack() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = mutableListOf<String>()
        val q = BlendAnalyzeQueue(BlendAnalyzeDeps(
            load = { emptyMap() },
            compute = { ref -> started.add(ref); gate.await(); BlendFixtures.an(ref, -10.0) },
            save = {},
        ), backgroundScope, concurrency = 10)
        assertTrue(q.beginPrefetch("a"))
        assertFalse(q.beginPrefetch("b"))
        for (ref in listOf("a", "b", "c")) q.submit(ref, now, playback)
        runCurrent()
        assertEquals(listOf("b"), started)
        q.endPrefetch()
        runCurrent()
        assertEquals(listOf("b", "a"), started)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("b", "a", "c"), started)
    }
}
