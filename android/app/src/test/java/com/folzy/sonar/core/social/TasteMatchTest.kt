package com.folzy.sonar.core.social

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test

/** «Схожесть» вкуса — те же случаи, что `TasteMatchTests.swift` и `taste-match.test.ts`: цифры обязаны совпадать. */
class TasteMatchTest {
    private fun artist(name: String, plays: Int, ref: String? = null) = TasteArtist(name = name, ref = ref, plays = plays)

    private fun track(ref: String, artist: String = "A", title: String = ref) = TasteLike(ref, title, artist)

    private fun likes(count: Int) = (0 until count).map { track("sc:$it") }

    private fun side(artists: List<TasteArtist>, likes: List<TasteLike> = emptyList()) = TasteSide.ofLikes(artists, likes)

    @Test
    fun identicalIsHundredVery() {
        val me = side(listOf(artist("A", 10), artist("B", 5)), likes(20))
        val match = assertNotNull(TasteMath.match(me, me))
        assertEquals(100, match.percent)
        assertEquals(TasteLevel.Very, match.level)
    }

    @Test
    fun nothingInCommonIsZero() {
        val match = assertNotNull(
            TasteMath.match(side(listOf(artist("A", 10)), listOf(track("sc:1"))), side(listOf(artist("B", 10)), listOf(track("sc:2", "B")))),
        )
        assertEquals(0, match.percent)
        assertEquals(TasteLevel.Different, match.level)
        assertEquals(emptyList(), match.artists)
        assertEquals(emptyList(), match.tracks)
    }

    @Test
    fun artistSharesAreWeighted() {
        // у меня A — 3/4, B — 1/4; у друга наоборот → 0.5 → √0.5 ≈ 71
        val match = assertNotNull(
            TasteMath.match(side(listOf(artist("A", 30), artist("B", 10))), side(listOf(artist("A", 10), artist("B", 30)))),
        )
        assertEquals(71, match.percent)
        assertEquals(TasteLevel.Similar, match.level)
    }

    @Test
    fun likesUseFloorOfTwenty() {
        val mine = likes(40)
        val full = TasteMath.match(side(listOf(artist("A", 1)), mine), side(listOf(artist("A", 1)), mine.take(20)))
        assertEquals(100, full?.percent)
        val few = TasteMath.match(side(listOf(artist("A", 1)), mine), side(listOf(artist("A", 1)), mine.take(2)))
        assertEquals(85, few?.percent)
    }

    @Test
    fun fallbacksAndNull() {
        assertEquals(100, TasteMath.match(side(listOf(artist("A", 1))), side(listOf(artist("A", 1)), listOf(track("x"))))?.percent)
        // только лайки: 1 / 20 → √0.05 ≈ 22
        assertEquals(22, TasteMath.match(side(emptyList(), listOf(track("x"))), side(listOf(artist("A", 1)), listOf(track("x"))))?.percent)
        assertNull(TasteMath.match(side(emptyList()), side(listOf(artist("A", 1)))))
    }

    @Test
    fun crossServiceArtistMatchesByNameKeepingMyRefAndTheirAvatar() {
        val theirs = artist("шипы", 5, ref = "yma:9").copy(avatarUrl = "https://img/a.jpg")
        val match = assertNotNull(TasteMath.match(side(listOf(artist("Шипы ", 5, ref = "sca:1"))), side(listOf(theirs))))
        assertEquals(listOf(TasteArtist("Шипы ", "sca:1", "https://img/a.jpg", 5)), match.artists)
    }

    @Test
    fun sharedArtistsOrderedByWeight() {
        val match = assertNotNull(
            TasteMath.match(
                side(listOf(artist("A", 1), artist("B", 8), artist("C", 1))),
                side(listOf(artist("A", 1), artist("B", 8), artist("D", 1))),
            ),
        )
        assertEquals(listOf("B", "A"), match.artists.map { it.name })
    }

    @Test
    fun sharedTracksByRefOrNameDedupedAndCapped() {
        val mine = listOf(track("sc:1", "A", "Один"), track("ym:2", "B", "Два"), track("sc:3", "C"), track("sc:1", "A", "Один"))
        val theirs = listOf(track("sc:1", "A", "Один"), track("sc:77", "b", "два"))
        assertEquals(listOf("sc:1", "ym:2"), TasteMath.match(side(emptyList(), mine), side(emptyList(), theirs))?.tracks?.map { it.ref })
        assertEquals(TasteMath.TRACKS_SHOWN, TasteMath.match(side(emptyList(), likes(9)), side(emptyList(), likes(9)))?.tracks?.size)
    }

    @Test
    fun levelThresholdsAndKey() {
        assertEquals(
            listOf(TasteLevel.Different, TasteLevel.Similar, TasteLevel.Similar, TasteLevel.Very, TasteLevel.Very),
            listOf(59, 60, 84, 85, 100).map(TasteMath::level),
        )
        assertEquals("елка и ко", TasteMath.key("  Ёлка   и  Ко "))
        assertEquals(TasteLevel.Different, TasteLevel.of("что-то новое"))
        assertEquals(TasteLevel.Very, TasteLevel.of("very"))
    }

    @Test
    fun demoFriendIsDeterministic() {
        val me = side(listOf(artist("A", 50), artist("B", 30), artist("C", 20), artist("D", 10)), likes(9))
        val friend = TasteMath.demoFriend(me)
        assertEquals(listOf("sc:0", "sc:3", "sc:6"), friend.likes.map { it.ref })
        val match = assertNotNull(TasteMath.match(me, friend))
        // как на ПК: √(0.7 · 0.377 + 0.3 · 0.15) ≈ 56
        assertEquals(56, match.percent)
        assertEquals(listOf("A", "B", "D"), match.artists.map { it.name }.sorted())
        assertEquals(match.percent, TasteMath.match(me, TasteMath.demoFriend(me))?.percent)
    }

    @Test
    fun trackSideKeepsMyTracksPlayable() {
        val mine = listOf(com.folzy.sonar.core.model.Track("sc:1", "Один", "A"), com.folzy.sonar.core.model.Track("sc:2", "Два", "B"))
        val match = assertNotNull(
            TasteMath.match(TasteSide.ofTracks(emptyList(), mine), side(emptyList(), listOf(track("ym:5", "b", "два")))),
        )
        assertEquals(listOf("sc:2"), match.tracks.map { it.ref })
    }
}
