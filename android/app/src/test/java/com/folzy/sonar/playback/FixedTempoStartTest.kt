package com.folzy.sonar.playback

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendBars
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import java.io.IOException
import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FixedTempoStartTest {
    private fun track(id: Int) = Track("sc:$id", "Трек $id", "Исполнитель")
    private val a = track(1)
    private val b = track(2)
    private val c = track(3)
    private val d = track(4)

    private fun analysis(t: Track, bpm: Double = 145.0, value: Double = 0.8, stable: Boolean = true): BlendAnalysis {
        val rows = List(4) { value }
        return BlendFixtures.track(t.ref, bpm, gridStable = stable).copy(bars = BlendBars(rows, rows, rows, rows))
    }
    private fun audio(t: Track) = SharedAudio(t.ref, "local", StreamSource.File("file:/synthetic/demo", "test"), null)
    private fun guide(t: Track, bpm: Double, value: Double, stable: Boolean = true) =
        checkNotNull(FixedTempoSelection.of(analysis(t, bpm, value, stable), t.ref))

    private fun start(
        profiles: List<BlendAnalysis> = listOf(analysis(a, 92.0, 0.1), analysis(b), analysis(c), analysis(d)),
        resolve: suspend (Track) -> SharedAudio = { audio(it) },
        confirm: suspend (Track, SharedAudio) -> Boolean = { _, _ -> true },
        first: suspend (Track) -> List<Track> = { listOf(c, d) },
        analyze: suspend (Track) -> BlendAnalysis? = { error("Анализ не ожидался") },
    ) = FixedTempoStart(
        profiles.associateBy { it.ref }::get, analyze, resolve, confirm, first,
        more = { error("До запуска пополнение не нужно") },
    )

    @Test fun selectedBIsCheckedBeforeLookupAndBecomesGuideInsteadOfPlayingA() = runTest {
        val calls = mutableListOf<String>()
        val prep = start(
            resolve = { calls += "source ${it.ref}"; audio(it) },
            confirm = { t, stream -> calls += "check ${stream.ref}"; t == b },
            first = { calls += "seed ${it.ref}"; listOf(a, b, c, c, d) },
        )
        val result = assertIs<TempoStart.Ready>(prep.prepare(b, a.ref, { true }, { true }))
        assertEquals(listOf("source sc:2", "check sc:2", "seed sc:2", "source sc:3", "source sc:4"), calls)
        assertEquals(b.ref, result.guide.seedRef)
        assertEquals(145.0, result.guide.bpm)
        assertEquals(b.ref, result.prepared?.ref)
        assertEquals(listOf(c, d), result.tracks)
    }

    @Test fun currentSeedDoesNotReopenAndAReadyTrackDoesNotWaitForColdAnalysis() = runTest {
        val calls = mutableListOf<Track>()
        val prep = start(
            profiles = listOf(analysis(b), analysis(d)),
            resolve = { calls += it; delay(7); audio(it) },
            confirm = { _, _ -> error("Играющий трек не перезапускаем") },
            analyze = { delay(50_000); analysis(it) },
        )
        val result = assertIs<TempoStart.Ready>(prep.prepare(b, b.ref, { true }, { true }))
        assertNull(result.prepared)
        assertEquals(listOf(d), result.tracks)
        assertEquals(listOf(d), calls)
        assertEquals(7L, testScheduler.currentTime)
    }

    @Test fun twoCachedMatchesOnlyPayForTheirTwoSourceChecks() = runTest {
        val prep = start(resolve = { delay(7); audio(it) })
        val ready = assertIs<TempoStart.Ready>(prep.prepare(b, b.ref, { true }, { true }))
        assertEquals(listOf(c, d), ready.tracks)
        assertEquals(14L, testScheduler.currentTime)
    }

    @Test fun cachedRankingWinsOverServiceOrderAndAllowsGradualTempoChange() = runTest {
        val guide = guide(b, 145.0, 0.8)
        val after = guide(c, 151.0, 0.8)
        assertNotNull(guide.score(guide(d, 155.0, 0.8), after, 1))
        assertNull(guide.score(guide(d, 145.0, 0.13), after, 0))
        assertNull(guide.score(guide(d, 155.0, 0.55), guide(c, 150.0, 0.58), 0))
        val prep = start(listOf(analysis(b), analysis(c, value = 0.59), analysis(d, bpm = 149.0)))
        val result = assertIs<TempoStart.Ready>(prep.prepare(b, b.ref, { true }, { true }))
        assertEquals(listOf(d, c), result.tracks)
    }

    @Test fun unreliableTempoUsesSoundWithoutInventingABeatGrid() = runTest {
        val anchor = guide(b, 75.0, 0.85)
        assertNull(anchor.score(guide(c, 150.0, 0.85), null, 0))
        val prep = start(listOf(analysis(b, stable = false), analysis(c, value = 0.57), analysis(d, stable = false)))
        val ready = assertIs<TempoStart.Ready>(prep.prepare(b, b.ref, { true }, { true }))
        assertNull(ready.guide.bpm)
        assertEquals(listOf(d), ready.tracks)
        assertNull(FixedTempoSelection.of(analysis(a), b.ref))
        assertNull(FixedTempoSelection.of(analysis(a, value = Double.NaN), a.ref))
        assertNull(FixedTempoSelection.of(analysis(a).copy(bars = analysis(a).bars.copy(mid = listOf(1.0))), a.ref))
        val loud = analysis(d).copy(loudness = 0.0)
        assertEquals(0.0, guide(b, 145.0, 0.8).score(checkNotNull(FixedTempoSelection.of(loud, d.ref)), null, 0))
    }

    @Test fun staleOrUnavailableSourceNeverRequestsRecommendations() = runTest {
        var lookedUp = false
        val prep = start(confirm = { _, _ -> false }, first = { lookedUp = true; listOf(c) })
        assertEquals(TempoStart.Failed(TempoFailure.SOURCE), prep.prepare(b, a.ref, { true }, { true }))
        assertFalse(lookedUp)
        val wrong = start(resolve = { audio(a) })
        assertEquals(TempoStart.Failed(TempoFailure.SOURCE), wrong.prepare(b, a.ref, { true }, { true }))
        assertEquals(TempoStart.Cancelled, prep.prepare(b, a.ref, { false }, { true }))
        assertEquals(TempoStart.Failed(TempoFailure.SOURCE), prep.prepare(b, a.ref, { true }, { false }))
    }

    @Test fun noMapNoMatchNetworkAndSourceRemainDistinct() = runTest {
        val cases = listOf(
            start(profiles = emptyList(), analyze = { null }) to TempoFailure.RHYTHM,
            start(first = { listOf(a) }) to TempoFailure.MATCH,
            start(first = { emptyList() }) to TempoFailure.MATCH,
            start(first = { throw IOException() }) to TempoFailure.NETWORK,
            start(resolve = { throw IOException() }) to TempoFailure.NETWORK,
            start(confirm = { _, _ -> false }) to TempoFailure.SOURCE,
            start(first = { listOf(c.copy(available = false)) }) to TempoFailure.SOURCE,
        )
        for ((candidate, failure) in cases) {
            assertEquals(TempoStart.Failed(failure), candidate.prepare(b, a.ref, { true }, { true }))
        }
    }

    @Test fun staleSelectionOrCancellationCannotPublishLateResults() = runTest {
        var active = true
        val pending = start(first = { delay(4_000); listOf(c) })
        val answer = async { pending.prepare(b, a.ref, { active }, { true }) }
        runCurrent()
        active = false
        assertEquals(TempoStart.Cancelled, answer.await())
        active = true
        val cancelled = async { pending.prepare(b, a.ref, { active }, { true }) }
        runCurrent()
        cancelled.cancel()
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(4_000L, testScheduler.currentTime)
    }

    @Test fun partialResultSurvivesASlowSecondCheckAndOverallTimeoutIsBounded() = runTest {
        val prep = start(resolve = { if (it == d) delay(12_000); audio(it) })
        val first = assertIs<TempoStart.Ready>(prep.prepare(b, b.ref, { true }, { true }))
        assertEquals(listOf(c), first.tracks)
        assertEquals(500L, testScheduler.currentTime)
        val unresponsive = start(first = { delay(60_000); listOf(c) })
        assertEquals(TempoStart.Failed(TempoFailure.NETWORK), unresponsive.prepare(b, b.ref, { true }, { true }))
        assertEquals(35_500L, testScheduler.currentTime)
    }

    @Test fun blockedAndUnavailableCandidatesAreNotAnalyzed() = runTest {
        val probes = mutableListOf<String>()
        val prep = start(
            profiles = listOf(analysis(b)),
            first = { listOf(a, c, d) },
            resolve = { if (it == c) error("Источник недоступен"); audio(it) },
            analyze = { probes += it.ref; analysis(it) },
        )
        val ready = assertIs<TempoStart.Ready>(prep.prepare(b, b.ref, { true }, { it != a }))
        assertEquals(listOf(d), ready.tracks)
        assertEquals(listOf(d.ref), probes)
    }
}
