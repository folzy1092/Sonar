package com.folzy.sonar.core.storage

import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** «Набор в дорогу» — те же случаи, что ПК `windows/src/lib/travel-set.test.ts` и `TravelSetTests.swift` на iPhone. */
class TravelSetTest {
    private fun track(ref: String, minutes: Int = 30, available: Boolean = true) =
        Track(ref = ref, title = ref, artist = "a", durationMs = minutes * 60_000, available = available)

    private fun tracks(vararg refs: String) = refs.map { track(it) }

    @Test
    fun alternatesUntilHoursFilled() {
        val list = TravelSet.pick(tracks("w1", "w2", "w3"), tracks("l1", "l2"), hours = 1.5, have = emptySet())
        assertEquals(listOf("w1", "l1", "w2"), list.map { it.ref })
        assertEquals(1.5, TravelSet.hoursOf(list))
        assertEquals("1.5", TravelSet.hoursText(1.5))
        assertEquals("2", TravelSet.hoursText(2.0))
    }

    @Test
    fun skipsUnavailableDownloadedAndRepeats() {
        val wave = listOf(track("w1"), track("x", available = false))
        val liked = tracks("w1", "l1", "l2", "l3")
        val list = TravelSet.pick(wave, liked, hours = 2.0, have = setOf("l1"))
        assertEquals(listOf("w1", "l2", "l3"), list.map { it.ref })
    }

    @Test
    fun unknownLengthCountsAsAverageTrack() {
        assertEquals(0.1, TravelSet.hoursOf(listOf(track("a", minutes = 0))))
        assertEquals(80, TravelSet.waveWanted(8))
        assertEquals(120, TravelSet.waveWanted(20))
    }

    @Test
    fun skipsTracksThatCannotBeDownloadedAsFiles() {
        val list = TravelSet.pick(tracks("yt:1", "sp:2", "local:3", "sc:4"), tracks("sc:5"), hours = 8.0, have = emptySet())
        assertEquals(listOf("sc:4", "sc:5"), list.map { it.ref })
    }

    @Test
    fun takesFromTheOtherSourceWhenOneRunsOut() {
        val list = TravelSet.pick(emptyList(), tracks("l1", "l2", "l3"), hours = 1.5, have = emptySet())
        assertEquals(listOf("l1", "l2", "l3"), list.map { it.ref })
    }

    @Test
    fun haveRefsCountsDownloadedAndQueuedButNotFailed() {
        val have = TravelSet.haveRefs(
            downloaded = tracks("a"),
            states = mapOf("b" to DownloadState.Queued, "c" to DownloadState.Failed("x")),
        )
        assertEquals(setOf("a", "b"), have)
    }

    @Test
    fun planPacksWhenThereIsSomethingToDownload() = runBlocking {
        val plan = TravelSet.plan(1, wave = { tracks("w1", "w2") }, liked = tracks("l1"), have = emptySet())
        val pack = assertIs<TravelSet.Plan.Pack>(plan)
        assertEquals(listOf("w1", "l1"), pack.tracks.map { it.ref })
        assertEquals(1.0, pack.hours)
    }

    @Test
    fun planSaysNothingToPackWhenWaveSilentAndNoLikes() = runBlocking {
        assertEquals(TravelSet.Plan.NothingToPack, TravelSet.plan(2, wave = { emptyList() }, liked = emptyList(), have = emptySet()))
    }

    @Test
    fun planSaysAllDownloadedWhenEverythingIsAlreadyThere() = runBlocking {
        val plan = TravelSet.plan(2, wave = { tracks("w1") }, liked = tracks("l1"), have = setOf("w1", "l1"))
        assertEquals(TravelSet.Plan.AllDownloaded, plan)
    }

    @Test
    fun planAsksWaveForTenTracksPerHour() = runBlocking {
        var asked = 0
        TravelSet.plan(4, wave = { asked = it; emptyList() }, liked = emptyList(), have = emptySet())
        assertEquals(40, asked)
    }

    @Test
    fun collectWaveGathersPortionsUntilWanted() = runBlocking {
        var calls = 0
        val out = TravelSet.collectWave(5, start = { tracks("a", "b") }, more = { calls++; tracks("c$calls", "d$calls") })
        assertEquals(listOf("a", "b", "c1", "d1", "c2", "d2"), out.map { it.ref })
    }

    @Test
    fun collectWaveStopsWhenWaveRunsDry() = runBlocking {
        val out = TravelSet.collectWave(50, start = { tracks("a") }, more = { emptyList() })
        assertEquals(listOf("a"), out.map { it.ref })
    }

    @Test
    fun collectWaveKeepsWhatWasGatheredOnServiceFailure() = runBlocking {
        var first = true
        val out = TravelSet.collectWave(50, start = { tracks("a") }, more = { if (first) { first = false; tracks("b") } else error("сервис упал") })
        assertEquals(listOf("a", "b"), out.map { it.ref })
    }

    @Test
    fun collectWaveWithFailedStartIsEmptyAndDoesNotAskForMore() = runBlocking {
        var moreCalled = false
        val out = TravelSet.collectWave(10, start = { error("нет ответа") }, more = { moreCalled = true; tracks("x") })
        assertTrue(out.isEmpty())
        assertTrue(!moreCalled)
    }

    @Test
    fun collectWaveDoesNotSwallowCancellation() {
        assertFailsWith<CancellationException> {
            runBlocking { TravelSet.collectWave(10, start = { throw CancellationException("стоп") }, more = { emptyList() }) }
        }
    }
}
