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
    fun `question follows the hour of the day`() {
        assertEquals("Что включим\nэтим утром?", HomeLogic.question(5))
        assertEquals("Что включим\nэтим утром?", HomeLogic.question(11))
        assertEquals("Что включим\nэтим днём?", HomeLogic.question(12))
        assertEquals("Что включим\nэтим днём?", HomeLogic.question(17))
        assertEquals("Что включим\nэтим вечером?", HomeLogic.question(18))
        assertEquals("Что включим\nэтим вечером?", HomeLogic.question(22))
    }

    @Test
    fun `question at night covers late evening and small hours`() {
        assertEquals("Что включим\nэтой ночью?", HomeLogic.question(23))
        assertEquals("Что включим\nэтой ночью?", HomeLogic.question(0))
        assertEquals("Что включим\nэтой ночью?", HomeLogic.question(4))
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
    fun `mix titles are the strings the dictionaries know`() {
        assertEquals(listOf("Капсула дня", "Для вас", "Открытия"), HomeMix.entries.map { it.titleKey })
    }
}
