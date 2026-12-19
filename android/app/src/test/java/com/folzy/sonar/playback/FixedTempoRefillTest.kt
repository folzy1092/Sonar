package com.folzy.sonar.playback

import com.folzy.sonar.core.blend.BlendFixedTempoTarget
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FixedTempoRefillTest {
    private fun track(n: Int) = Track(ref = "sc:$n", title = "T$n", artist = "A$n")

    @Test
    fun consumesSpareInitialCandidatesThenMoreWithoutDuplicates() = runTest {
        var requests = 0
        val refill = FixedTempoRefill(listOf(track(1), track(2))) {
            requests += 1
            listOf(track(2), track(3), track(4))
        }
        assertFalse(refill.canSearch(left = 3, nowMs = 0))
        assertTrue(refill.canSearch(left = 2, nowMs = 0))
        refill.search(slots = 1, nowMs = { 0 }, stillCurrent = { true }, eligible = { true }) { it == track(2) }
        assertEquals(listOf(track(2)), refill.takeReady(left = 2) { true })
        assertEquals(0, requests)
        refill.search(slots = 2, nowMs = { 0 }, stillCurrent = { true }, eligible = { true }) { true }
        assertEquals(listOf(track(3), track(4)), refill.takeReady(left = 1) { true })
        assertEquals(1, requests)
    }

    @Test
    fun rejectsLateTrackAfterSessionEndsAndRechecksFiltersBeforeCommit() = runTest {
        val refill = FixedTempoRefill(listOf(track(1), track(2))) { error("запрос сети не нужен") }
        var active = true
        refill.search(slots = 3, nowMs = { 0 }, stillCurrent = { active }, eligible = { true }) {
            if (it == track(2)) active = false
            true
        }
        // Принятый ранее трек не проходит новый дизлайк/«Никогда», запоздалый трек 2 не попал в буфер.
        assertEquals(emptyList(), refill.takeReady(left = 0) { it != track(1) })
    }

    @Test
    fun timeoutKeepsPartialBatchAndDoesNotWaitForSlowCandidate() = runTest {
        val refill = FixedTempoRefill(listOf(track(1), track(2), track(3))) { error("запрос сети не нужен") }
        refill.search(slots = 3, nowMs = { 0 }, stillCurrent = { true }, eligible = { true }) {
            if (it == track(2)) delay(60_000)
            true
        }
        assertEquals(25_000L, testScheduler.currentTime)
        assertEquals(listOf(track(1)), refill.takeReady(left = 0) { true })
    }

    @Test
    fun tenAcceptedTracksAcrossRefillsKeepTheOriginalEffectiveBeatGrid() = runTest {
        val refill = FixedTempoRefill((1..12).map(::track)) { emptyList() }
        val target = requireNotNull(BlendFixedTempoTarget.of(BlendFixtures.track("sc:seed", bpm = 150.0), 1.05))
        fun bpm(track: Track): Double {
            val n = track.ref.substringAfter(':').toInt()
            return if (n % 6 == 0) 120.0 else 155.0 + n % 4
        }
        val played = buildList {
            repeat(5) {
                refill.search(slots = 2, nowMs = { 0 }, stillCurrent = { true }, eligible = { true }) {
                    target.rate(BlendFixtures.track(it.ref, bpm = bpm(it))) != null
                }
                addAll(refill.takeReady(left = 1) { true })
            }
        }
        assertEquals(10, played.map { it.ref }.distinct().size)
        for (track in played) {
            val candidate = BlendFixtures.track(track.ref, bpm = bpm(track))
            assertEquals(157.5, candidate.bpm * requireNotNull(target.rate(candidate)), 1e-8)
        }
    }

    @Test
    fun sparseCandidatesBackOffAndCapAnalysisWork() = runTest {
        var checked = 0
        val refill = FixedTempoRefill(emptyList()) { (1..15).map(::track) }
        refill.search(slots = 2, nowMs = { 100 }, stillCurrent = { true }, eligible = { true }) {
            checked += 1
            false
        }
        assertEquals(8, checked)
        assertFalse(refill.canSearch(left = 0, nowMs = 20_099))
        assertTrue(refill.canSearch(left = 0, nowMs = 20_100))
    }
}
