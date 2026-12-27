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
    fun tenTransitionsKeepTheNaturalBeatAndPersonalRateAcrossServicesAndRefills() = runTest {
        for ((base, energy) in listOf(145.0 to 0.85, 83.0 to 0.15)) {
            for (mixed in listOf(false, true)) {
                val own = SoundState(rate = 1.17, pitch = -1.5, pitchLinked = mixed)
                val seed = track(0)
                val rows = (1..12).map { n -> if (mixed && n % 2 == 1) track(n).copy(ref = "ym:$n") else track(n) }
                val analysis = (listOf(seed) + rows).mapIndexed { i, row ->
                    val value = if (i in listOf(4, 8)) 1.0 - energy else energy
                    val part = List(8) { value }
                    row.ref to BlendFixtures.track(row.ref, bpm = base + i).copy(bars =
                        com.folzy.sonar.core.blend.BlendBars(part, part, part, part))
                }.toMap()
                val guide = checkNotNull(FixedTempoSelection.of(analysis[seed.ref], seed.ref))
                val refill = FixedTempoRefill(rows.take(6)) { rows.drop(6) }
                val played = mutableListOf<Track>()
                var sound = own
                repeat(8) {
                    val tail = played.lastOrNull()?.let { FixedTempoSelection.of(analysis[it.ref], it.ref) }
                    val picker = FixedTempoPicker(guide, tail, analysis::get, { true }) { error("всё из кэша") }
                    refill.search(2, { 0 }, { true }, { true }, picker) { picker.prepare(it) { true } }
                    for (track in refill.takeReady(1) { true }) {
                        played += track
                        sound = sound.forNextTrack(true)
                        assertEquals(own, sound)
                        assertEquals(base, guide.bpm)
                        assertEquals(1.17, sound.exactRate)
                        assertEquals(own, RoomSound.effective(sound, false, null))
                    }
                }
                assertEquals(rows.filterIndexed { i, _ -> i + 1 !in listOf(4, 8) }, played)
                assertEquals(10, played.map { it.ref }.distinct().size)
                assertEquals(1.0, sound.forNextTrack(false).rate)
                assertEquals(own.pitch, sound.forNextTrack(false).pitch)
            }
        }
    }

    @Test
    fun staleLanguageResponseNeverLeaksIntoTheNextPortion() = runTest {
        var current = true
        var attempt = 0
        val refill = FixedTempoRefill(emptyList()) {
            if (attempt++ == 0) {
                current = false
                listOf(track(1))
            } else listOf(track(2))
        }
        refill.search(1, { 0L }, { current }, { true }) { true }
        assertTrue(refill.takeReady(0) { true }.isEmpty())
        refill.changeOptions()
        current = true
        assertTrue(refill.canSearch(0, 0L))
        refill.search(1, { 0L }, { current }, { true }) { true }
        assertEquals(listOf(track(2)), refill.takeReady(0) { true })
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
