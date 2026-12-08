package com.folzy.sonar.core.offline

import com.folzy.sonar.core.history.PlaySignal
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** «Sonar Mix офлайн» — порт `ios/SonarTests/OfflineMixTests.swift` и `offline-mix.test.ts` на тех же данных. */
class OfflineMixTest {
    private data class Cand(override val ref: String, override val artist: String) : MixCandidate

    private val now = 1_000.0 * 86_400_000
    private val day = 86_400_000.0

    private fun tr(ref: String, artist: String? = null) = Cand(ref, artist ?: ref)

    private fun input(liked: Set<String> = emptySet(), signals: List<MixSignalLike> = emptyList(), recentTags: List<String> = emptyList()) =
        MixInput(liked = liked, signals = signals, recentTags = recentTags, now = now)

    @Test
    fun tagAffinityShareOfRecentTags() {
        assertEquals(0.5, OfflineMix.tagAffinity(listOf("lofi", "rock"), setOf("lofi")))
        assertEquals(0.0, OfflineMix.tagAffinity(emptyList(), setOf("lofi")))
        assertEquals(0.0, OfflineMix.tagAffinity(listOf("lofi"), emptySet()))
    }

    @Test
    fun likedWithoutHistoryBeatsStranger() {
        assertTrue(OfflineMix.score(null, liked = true, recent = emptySet(), now = now) > OfflineMix.score(null, liked = false, recent = emptySet(), now = now))
    }

    @Test
    fun skipsLowerTheTrack() {
        val clean = OfflineMix.score(MixSignalLike("a", plays = 5, lastPlayed = now - 10 * day), false, emptySet(), now)
        val skipped = OfflineMix.score(MixSignalLike("a", plays = 5, lastPlayed = now - 10 * day, skips = 5), false, emptySet(), now)
        assertTrue(skipped < clean)
    }

    @Test
    fun justPlayedDoesNotCrawForward() {
        val minuteAgo = OfflineMix.score(MixSignalLike("a", plays = 3, lastPlayed = now - 60_000), false, emptySet(), now)
        val dayAgo = OfflineMix.score(MixSignalLike("a", plays = 3, lastPlayed = now - day), false, emptySet(), now)
        assertTrue(minuteAgo < dayAgo)
    }

    @Test
    fun rankWithoutRandomness() {
        val pool = listOf(tr("x"), tr("liked"), tr("played"), tr("tagged"))
        val got = OfflineMix.rank(
            pool,
            input(
                liked = setOf("liked"),
                signals = listOf(MixSignalLike("played", plays = 20, lastPlayed = now - 3 * day), MixSignalLike("tagged", tags = listOf("lofi"))),
                recentTags = listOf("lofi", "lofi"),
            ),
        ) { 0.0 }
        assertEquals(listOf("played", "liked", "tagged", "x"), got.map { it.ref })
    }

    @Test
    fun rankKeepsOnlyPoolAndLength() {
        val pool = (0 until OfflineMix.LENGTH + 10).map { tr("r$it") }
        val got = OfflineMix.rank(pool, input(signals = listOf(MixSignalLike("чужой", plays = 100)))) { Math.random() }
        assertEquals(OfflineMix.LENGTH, got.size)
        assertTrue(got.all { it.ref.startsWith("r") })
    }

    @Test
    fun randomnessReordersEquals() {
        val seq = ArrayDeque(listOf(0.1, 0.9, 0.5))
        val got = OfflineMix.rank(listOf(tr("a"), tr("b"), tr("c")), input()) { seq.removeFirstOrNull() ?: 0.0 }
        assertEquals(listOf("b", "c", "a"), got.map { it.ref })
    }

    @Test
    fun equalScoresKeepPoolOrder() {
        val got = OfflineMix.rank(listOf(tr("a"), tr("b"), tr("c")), input()) { 0.0 }
        assertEquals(listOf("a", "b", "c"), got.map { it.ref })
    }

    @Test
    fun spreadArtistsNoRepeatWhileOthersLeft() {
        val got = OfflineMix.spreadArtists(listOf(tr("1", "A"), tr("2", "A"), tr("3", "B"), tr("4", "A")))
        assertEquals(listOf("A", "B", "A", "A"), got.map { it.artist })
    }

    @Test
    fun buildSignalsFromHistory() {
        val at = 1_000_000L
        val later = 5_000_000L
        val signals = listOf(
            PlaySignal("a", listOf("x"), PlaySignal.Kind.Play, 1.0, at),
            PlaySignal("a", listOf("x"), PlaySignal.Kind.Finish, 1.0, later),
            PlaySignal("a", listOf("x"), PlaySignal.Kind.Play, 1.0, later),
            PlaySignal("a", listOf("x"), PlaySignal.Kind.Skip, 1.0, at),
            PlaySignal("чужой", listOf("y"), PlaySignal.Kind.Play, 1.0, at),
        )
        val a = Track(ref = "a", title = "a", artist = "Artist", tags = "Lo-Fi, chill 2016")
        val built = OfflineMixSignals.build(listOf("a", "b"), signals, listOf(a), listOf(a))
        assertEquals(listOf("a", "b"), built.signals.map { it.ref })
        assertEquals(2, built.signals[0].plays, "дослушанное не считается вторым прослушиванием")
        assertEquals(1, built.signals[0].skips)
        assertEquals(5_000_000.0, built.signals[0].lastPlayed)
        assertEquals(MixSignalLike("b"), built.signals[1])
        assertEquals(listOf("lofi", "chill"), built.recentTags)
    }

    @Test
    fun tagsParseSimplified() {
        assertEquals(listOf("hiphop", "rap", "cloud"), OfflineMixTags.parse("Hip-hop & Rap, Cloud Rap", emptyList()))
        assertEquals(emptyList(), OfflineMixTags.parse("2016 808 ab", emptyList()))
        assertEquals(listOf("rock"), OfflineMixTags.parse("kino rock", listOf("kino")))
        assertEquals(OfflineMixTags.MAX_TAGS, OfflineMixTags.parse((1..12).joinToString(",") { "tag$it" }, emptyList()).size)
    }
}
