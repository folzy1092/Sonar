package com.folzy.sonar.features.home

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HomeLogicTest {
    private fun tracks(count: Int, prefix: String = "t") = List(count) { Track(ref = "sc:$prefix$it", title = "T$it", artist = "A$it") }

    @Test
    fun `greetings at every local boundary and midnight`() {
        val cases = mapOf("04:59" to "Доброй ночи", "05:00" to "Доброе утро", "11:59" to "Доброе утро",
            "12:00" to "Добрый день", "17:59" to "Добрый день", "18:00" to "Добрый вечер",
            "22:59" to "Добрый вечер", "23:00" to "Доброй ночи", "23:59" to "Доброй ночи", "00:00" to "Доброй ночи")
        cases.forEach { (clock, expected) ->
            assertEquals(expected, HomeLogic.greeting(java.time.LocalTime.parse(clock).hour), clock)
        }
    }

    @Test
    fun `my wave plays only for the mix without a seed track and not on pause`() {
        val mix = WaveState(active = true)
        val byTrack = WaveState(active = true, seed = tracks(1).first())

        assertTrue(HomeLogic.myWavePlaying(mix, isPlaying = true))
        assertFalse(HomeLogic.myWavePlaying(mix, isPlaying = false))
        assertFalse(HomeLogic.myWavePlaying(byTrack, isPlaying = true))
        assertFalse(HomeLogic.myWavePlaying(WaveState(), isPlaying = true))
    }

    @Test
    fun `mode chip is hidden for the default mode only`() {
        assertFalse(HomeLogic.showModeChip(WaveState(mode = WaveMode.Own)))
        assertTrue(HomeLogic.showModeChip(WaveState(mode = WaveMode.Calm)))
        assertTrue(HomeLogic.showModeChip(WaveState(mode = WaveMode.Fresh)))
    }

    @Test
    fun `mix cards keep iphone order and skip empty rows`() {
        val cards = HomeLogic.mixCards(capsule = tracks(2, "c"), forYou = emptyList(), discoveries = tracks(1, "d"))

        assertEquals(listOf(HomeMix.Capsule, HomeMix.Discoveries), cards.map { it.mix })
    }

    @Test
    fun `no data while loading shows placeholders`() {
        val content = HomeLogic.mixes(emptyList(), emptyList(), emptyList(), loading = true)

        assertEquals(MixesContent.Loading, content)
    }

    @Test
    fun `no data after loading shows the hint`() {
        val content = HomeLogic.mixes(emptyList(), emptyList(), emptyList(), loading = false)

        assertEquals(MixesContent.Hint, content)
    }

    @Test
    fun `service outage is not an empty library hint and does not mask cached cards`() {
        assertIs<MixesContent.Unavailable>(HomeLogic.mixes(emptyList(), emptyList(), emptyList(), loading = false, sourceFailed = true))
        assertIs<MixesContent.Cards>(HomeLogic.mixes(emptyList(), tracks(1), emptyList(), loading = false, sourceFailed = true))
    }

    @Test
    fun `existing listening history with no results never gets the new listener hint`() {
        val none = emptyList<Track>()
        assertEquals(MixesContent.NoMatches, HomeLogic.mixes(none, none, none, false, hasPersonalizationSeeds = true))
        assertEquals(MixesContent.Hint, HomeLogic.mixes(none, none, none, false, hasPersonalizationSeeds = false))
        assertEquals(MixesContent.Loading, HomeLogic.mixes(none, none, none, true, hasPersonalizationSeeds = true))
        assertEquals(MixesContent.Unavailable, HomeLogic.mixes(none, none, none, false, sourceFailed = true, hasPersonalizationSeeds = true))
        val real = tracks(1)
        assertEquals(MixesContent.Cards(listOf(MixCard(HomeMix.ForYou, real))),
            HomeLogic.mixes(none, real, none, true, sourceFailed = true, hasPersonalizationSeeds = true))
    }

    @Test
    fun `any data wins over loading`() {
        val content = HomeLogic.mixes(emptyList(), tracks(3), emptyList(), loading = true)

        assertIs<MixesContent.Cards>(content)
        assertEquals(listOf(HomeMix.ForYou), content.cards.map { it.mix })
    }

    @Test
    fun `recent keeps the first sixteen tracks`() {
        assertEquals(16, HomeLogic.recent(tracks(30)).size)
        assertEquals(3, HomeLogic.recent(tracks(3)).size)
        assertEquals("sc:t0", HomeLogic.recent(tracks(30)).first().ref)
    }

    @Test
    fun `recent pages hold four tracks and the last may be shorter`() {
        val pages = HomeLogic.recentPages(tracks(10))

        assertEquals(listOf(4, 4, 2), pages.map { it.size })
        assertTrue(HomeLogic.recentPages(emptyList()).isEmpty())
    }

    @Test
    fun `recent index maps page and row to the position in the list`() {
        val list = tracks(10)
        val pages = HomeLogic.recentPages(list)

        assertEquals(0, HomeLogic.recentIndex(0, 0))
        assertEquals(6, HomeLogic.recentIndex(1, 2))
        assertEquals(list[9].ref, list[HomeLogic.recentIndex(2, 1)].ref)
        assertEquals(pages[2][1].ref, list[HomeLogic.recentIndex(2, 1)].ref)
    }

    @Test
    fun `releases are cut to twenty`() {
        val all = List(35) { Album(ref = "ymalb:$it", title = "R$it", artist = "A") }

        assertEquals(20, HomeLogic.releases(all).size)
        assertEquals("ymalb:0", HomeLogic.releases(all).first().ref)
    }

    @Test
    fun `future releases in fallback and old cache never crowd out released albums`() {
        val today = java.time.LocalDate.of(2026, 12, 23)
        fun album(id: String, date: String? = null, year: Int? = null) =
            Album(ref = "ymalb:$id", title = id, artist = "A", released = date, year = year)
        val invalid = listOf(album("tomorrow", "2026-12-24"), album("2033", year = 2033), album("bad", "2026-02-30"))
        val released = listOf(album("today", "2026-12-23"), album("before", "2026-12-22"), album("only-year", year = 2026))
        assertEquals(released, HomeLogic.releases(List(8) { invalid }.flatten() + released, today))
    }

    @Test
    fun `mix titles are the strings the dictionaries know`() {
        assertEquals(listOf("Капсула дня", "Для вас", "Открытия"), HomeMix.entries.map { it.titleKey })
    }
}
