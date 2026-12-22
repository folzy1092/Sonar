package com.folzy.sonar.playback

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
    fun tenMatchesKeepTheSeedCharacterAtNaturalSpeed() = runTest {
        for (beat in listOf(0.12, 0.88)) {
            val seed = TempoSound(beat, beat, 1 - beat, 0.7, 0.0, 145.0)
            val other = seed.copy(attack = 1 - beat, bass = 1 - beat, body = beat)
            val refill = FixedTempoRefill((1..12).map(::track)) { emptyList() }
            var current = seed.copy(bpm = 151.0)
            val heard = mutableSetOf<String>()
            repeat(10) {
                val candidate = seed.copy(bpm = 155.0 + it % 2)
                assertEquals(null, seed.rank(other, current))
                assertEquals(null, seed.rank(seed.copy(bpm = 75.0), current))
                assertTrue(seed.rank(seed.copy(bpm = null), current) != null)
                refill.search(1, { 0 }, { true }, { true }) { seed.rank(candidate, current) != null }
                assertTrue(heard.add(refill.takeReady(2) { true }.single().ref))
                current = candidate
            }
        }
        val probe = BlendFixtures.track("sc:1", bpm = 150.0)
        assertEquals(150.0, TempoSound.of(probe)?.bpm)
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
