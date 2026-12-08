package com.folzy.sonar.features.home

import com.folzy.sonar.core.home.ChartAlbum
import com.folzy.sonar.core.home.ChartArtist
import com.folzy.sonar.core.home.ChartTrack
import com.folzy.sonar.core.home.Elsewhere
import com.folzy.sonar.core.home.SonarCharts
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Колонки чартов и сборка очереди «Продолжить» — как `HomeServerViews.swift` и `QueueHandoff.swift`. */
class HomeServerSectionTest {
    private fun chartTrack(i: Int) = ChartTrack("sc:$i", "T$i", "A$i", "http://c/$i", 1000, plays = 10, listeners = i)

    private fun charts(
        week: Int = 7,
        artists: List<ChartArtist> = emptyList(),
        albums: List<ChartAlbum> = emptyList(),
    ) = SonarCharts(week = (1..week).map(::chartTrack), rising = emptyList(), fresh = emptyList(), artists = artists, albums = albums)

    @Test
    fun `no charts give no columns`() {
        assertTrue(HomeServerView.columns(null).isEmpty())
        assertTrue(HomeServerView.columns(charts(week = 0)).isEmpty())
    }

    @Test
    fun `tracks column keeps five rows and plays the whole week from the tapped one`() {
        val column = HomeServerView.columns(charts()).single()
        assertEquals("Треки", column.title)
        assertEquals(5, column.rows.size)
        assertEquals("A2 · 2 слушателя", column.rows[1].sub)
        assertEquals("A1 · 1 слушатель", column.rows[0].sub)
        assertEquals(ChartAction.PlayWeek(4), column.rows[4].action)
    }

    @Test
    fun `artists need a track from soundcloud or yandex`() {
        val artists = listOf(
            ChartArtist("Sc", 5, 3, "http://a", trackRef = "sc:1"),
            ChartArtist("Ym", 5, 3, null, trackRef = "ym:2"),
            ChartArtist("Yt", 5, 3, null, trackRef = "yt:3"),
            ChartArtist("Old", 5, 3, null, trackRef = null),
        )
        val column = HomeServerView.columns(charts(week = 0, artists = artists)).single()
        assertEquals("Исполнители", column.title)
        assertEquals(listOf("Sc", "Ym"), column.rows.map { it.title })
        assertTrue(column.rows.all { it.round })
        assertEquals("3 слушателя", column.rows[0].sub)
    }

    @Test
    fun `albums column opens the album and empty columns are dropped`() {
        val albums = listOf(ChartAlbum("scalb:1", "LP", "Band", "http://l", plays = 4, listeners = 2))
        val columns = HomeServerView.columns(charts(albums = albums))
        assertEquals(listOf("Треки", "Альбомы"), columns.map { it.title })
        val row = columns.last().rows.single()
        assertEquals(ChartAction.OpenAlbum("scalb:1", "LP"), row.action)
        assertEquals("Band", row.sub)
    }

    private fun elsewhere(queue: List<String>? = null, index: Int? = null, total: Int? = null) = Elsewhere(
        state = Elsewhere.State(
            ref = "sc:2", positionMs = 5000, track = Elsewhere.Card("Zombie", "Cranberries"),
            queue = queue, queueIndex = index, queueTotal = total,
        ),
        updatedAt = 1000,
        device = Elsewhere.Device("PC", "windows"),
    )

    @Test
    fun `subtitle shows queue length only when there is a queue`() {
        assertEquals("Zombie · Cranberries", HomeServerView.resumeSubtitle(elsewhere()))
        assertEquals(
            "Zombie · Cranberries · 3 трека в очереди",
            HomeServerView.resumeSubtitle(elsewhere(listOf("sc:1", "sc:2", "sc:3"), 1, 3)),
        )
    }

    @Test
    fun `plan takes the window and counts what is left behind it`() {
        val plan = HomeServerView.plan("sc:2", listOf("sc:1", "sc:2", "sc:3"), 1, 10)
        assertEquals(HandoffPlan(listOf("sc:1", "sc:2", "sc:3"), 1, 7), plan)
        assertEquals(0, HomeServerView.plan("sc:2", listOf("sc:1", "sc:2"), 1, null).more)
    }

    @Test
    fun `broken window falls back to the current track alone`() {
        val one = HandoffPlan(listOf("sc:2"), 0, 0)
        assertEquals(one, HomeServerView.plan("sc:2", null, 1, 3))
        assertEquals(one, HomeServerView.plan("sc:2", listOf("sc:1", "sc:2"), null, 3))
        assertEquals(one, HomeServerView.plan("sc:2", listOf("sc:1", "sc:2"), 5, 3))
        assertEquals(one, HomeServerView.plan("sc:2", listOf("sc:1", "sc:2"), 0, 3))
        assertEquals(one, HomeServerView.plan("sc:2", listOf("sc:1", "", "sc:2"), 2, 3))
    }

    @Test
    fun `window is cut at two hundred`() {
        val refs = (0 until 250).map { "sc:$it" }
        val plan = HomeServerView.plan("sc:5", refs, 5, 250)
        assertEquals(200, plan.refs.size)
        assertEquals(50, plan.more)
    }

    @Test
    fun `missing refs go from the current track forward without duplicates and unsupported services`() {
        val plan = HandoffPlan(listOf("sc:1", "ym:2", "sc:3", "yt:4", "sc:3", "sc:5"), 2, 0)
        assertEquals(listOf("sc:3", "sc:5", "sc:1", "ym:2"), HomeServerView.missingRefs(plan, emptySet()))
        assertEquals(listOf("sc:3", "sc:1"), HomeServerView.missingRefs(plan, setOf("ym:2", "sc:5")))
    }

    private fun track(ref: String, title: String = ref) = Track(ref = ref, title = title, artist = "A")

    @Test
    fun `assemble drops refs without a card but never the current track`() {
        val plan = HandoffPlan(listOf("sc:1", "sc:2", "sc:3", "sc:4"), 2, 0)
        val cards = mapOf("sc:1" to track("sc:1"), "sc:4" to track("sc:4"), "sc:3" to track("sc:3", title = ""))
        val current = track("sc:3", "Current")
        val (tracks, index) = HomeServerView.assemble(plan, cards, current)
        assertEquals(listOf("sc:1", "sc:3", "sc:4"), tracks.map { it.ref })
        assertEquals("Current", tracks[index].title)
        assertEquals(1, index)
    }

    @Test
    fun `assemble prefers the fetched card of the current track`() {
        val plan = HandoffPlan(listOf("sc:1"), 0, 0)
        val (tracks, index) = HomeServerView.assemble(plan, mapOf("sc:1" to track("sc:1", "Fetched")), track("sc:1", "Card"))
        assertEquals("Fetched", tracks.single().title)
        assertEquals(0, index)
    }

    @Test
    fun `position is carried only once this very track plays`() {
        val playing = PlaybackState(current = track("sc:2"), isPlaying = true, isLoading = false)
        assertTrue(HomeServerView.readyToSeek(playing, "sc:2"))
        assertFalse(HomeServerView.readyToSeek(playing.copy(isLoading = true), "sc:2"))
        assertFalse(HomeServerView.readyToSeek(playing.copy(isPlaying = false), "sc:2"))
        assertFalse(HomeServerView.readyToSeek(playing, "sc:9"))
        assertFalse(HomeServerView.readyToSeek(PlaybackState(), "sc:2"))
    }
}
