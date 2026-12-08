package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.ArtistRef
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** `testTasteDecaysAndCountsSkips` из `LibraryHistoryTests.swift` и правила `Taste` из `PlayHistory.swift`. */
class TasteTest {
    private val now = 2_000_000_000_000L

    private fun signal(ref: String, artist: String, kind: PlaySignal.Kind, at: Long, weight: Double = 1.0) =
        PlaySignal(ref, listOf(artist), kind, weight, at)

    private val signals = listOf(
        signal("sc:1", "a", PlaySignal.Kind.Play, now),
        signal("sc:1", "a", PlaySignal.Kind.Finish, now),
        signal("sc:2", "b", PlaySignal.Kind.Play, now - 30 * DAY_MS),
        signal("sc:2", "b", PlaySignal.Kind.Finish, now - 30 * DAY_MS),
        signal("sc:3", "c", PlaySignal.Kind.Skip, now),
        signal("sc:4", "d", PlaySignal.Kind.Play, now - 200 * DAY_MS),
    )

    private val taste = Taste.build(signals, listOf(makeTrack("ym:9", "Liked")), now)

    @Test
    fun playsDecayWithHalfLife() {
        assertEquals(1.0, taste.plays.getValue("a"), 1e-9)
        assertEquals(0.5, taste.plays.getValue("b"), 1e-9)
    }

    @Test
    fun signalsOlderThanWindowAreIgnored() {
        assertNull(taste.plays["d"])
    }

    @Test
    fun skipsCountPerArtistAndPerTrack() {
        assertEquals(1.0, taste.skips.getValue("c"), 1e-9)
        assertEquals(1.0, taste.trackSkips.getValue("sc:3"), 1e-9)
    }

    @Test
    fun playAloneWeighsPointFourAndFinishAddsPointSix() {
        val playOnly = Taste.build(listOf(signal("sc:1", "a", PlaySignal.Kind.Play, now)), emptyList(), now)

        assertEquals(0.4, playOnly.plays.getValue("a"), 1e-9)
        assertEquals(1.0, taste.plays.getValue("a"), 1e-9)
    }

    @Test
    fun skipWeightComesFromSignal() {
        val soft = Taste.build(listOf(signal("sc:3", "c", PlaySignal.Kind.Skip, now, weight = 0.4)), emptyList(), now)

        assertEquals(0.4, soft.skips.getValue("c"), 1e-9)
    }

    @Test
    fun futureSignalDoesNotAmplify() {
        val future = Taste.build(listOf(signal("sc:1", "a", PlaySignal.Kind.Play, now + DAY_MS)), emptyList(), now)

        assertEquals(0.4, future.plays.getValue("a"), 1e-9)
    }

    @Test
    fun knownMeansLikedOrPlayedNotJustSkipped() {
        assertTrue(taste.isKnown(makeTrack("sc:5", "A")))
        assertTrue(taste.isKnown(makeTrack("sc:6", "liked")))
        assertFalse(taste.isKnown(makeTrack("sc:7", "C")))
        assertTrue(taste.likesArtist(makeTrack("sc:6", "Liked")))
    }

    @Test
    fun affinityRanksPlayedAboveSkipped() {
        assertTrue(taste.affinity(makeTrack("sc:5", "A")) > taste.affinity(makeTrack("sc:8", "B")))
        assertTrue(taste.affinity(makeTrack("sc:7", "C")) < 0)
        assertEquals(0.0, Taste().affinity(makeTrack("sc:1", "Z")))
    }

    @Test
    fun morePrefBeatsLessAmongCoAuthors() {
        val track = makeTrack("sc:1", "A").copy(artists = listOf(ArtistRef("sca:1", "A"), ArtistRef("sca:2", "B")))

        assertEquals(1.0, Taste(artistPref = mapOf("a" to -1.0, "b" to 1.0)).pref(track))
        assertEquals(-1.0, Taste(artistPref = mapOf("a" to -1.0)).pref(track))
        assertEquals(0.0, Taste().pref(track))
    }
}
