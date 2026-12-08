package com.folzy.sonar.playback.wave

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Сессия волны и серия ранних пропусков — порт `WaveTests.swift` (`testTwoEarlySkips…`, `testSoftSkipBreaksSeries`, `testServeUnserve`).
class WaveSessionTest {
    private var session = WaveSession()

    private fun ended(ref: String, artist: String, reward: Double, skip: Boolean, now: Long): Boolean {
        val result = session.ended(makeTrack(ref, artist), reward, skip, now)
        session = result.session
        return result.rebuild
    }

    @Test
    fun twoEarlySkipsPauseArtistAndSeriesRebuilds() {
        val now = 1_000_000L
        assertFalse(ended("sc:1", "A", -1.0, true, now))
        assertTrue(ended("sc:2", "A", -1.0, true, now), "две ранних подряд — пересобрать")
        assertTrue("a" in session.paused)
        assertTrue("a" in session.skippedArtists)
        // кулдаун минута
        assertFalse(ended("sc:3", "B", -1.0, true, now))
        assertFalse(ended("sc:4", "C", -1.0, true, now + 10))
        assertTrue(ended("sc:5", "D", -1.0, true, now + 61_000))
        // зашло — сид и снят минус
        ended("sc:6", "A", 1.0, false, now)
        assertEquals(listOf("sc:6"), session.good.map { it.ref })
        assertFalse("a" in session.skippedArtists)
    }

    @Test
    fun goodTrackIsNotDuplicated() {
        ended("sc:6", "A", 1.0, false, 0)
        ended("sc:7", "B", 1.0, false, 0)
        ended("sc:6", "A", 1.5, false, 0)
        assertEquals(listOf("sc:7", "sc:6"), session.good.map { it.ref })
    }

    @Test
    fun skipRunResetsOnNonEarlyOutcome() {
        ended("sc:1", "A", -1.0, true, 0)
        ended("sc:2", "A", 0.2, false, 0)
        ended("sc:3", "A", -1.0, true, 0)
        assertFalse("a" in session.paused, "между пропусками был нормальный трек")
    }

    @Test
    fun softSkipBreaksSeries() {
        var series = SkipSeries()
        fun push(reward: Double): Boolean {
            val step = series.push(reward, true, 0)
            series = step.series
            return step.rebuild
        }
        assertFalse(push(-1.0))
        assertFalse(push(-0.4))
        assertFalse(push(-1.0))
        assertTrue(push(-2.0), "👎 — тоже ранний")
    }

    @Test
    fun notSkippedResetsSeries() {
        val a = SkipSeries().push(-1.0, true, 0)
        val b = a.series.push(-1.0, false, 0)
        assertFalse(b.rebuild)
        assertFalse(b.series.push(-1.0, true, 0).rebuild, "серия началась заново")
    }

    @Test
    fun serveUnserve() {
        val track = makeTrack("sc:1", "A")
        var s = WaveSession().serve(track)
        assertEquals(1, s.servedCount["a"])
        s = s.unserve(track)
        assertTrue(s.served.isEmpty())
        assertNull(s.servedCount["a"])
    }

    @Test
    fun sessionIsImmutable() {
        val before = WaveSession()
        before.serve(makeTrack("sc:1", "A"))
        assertTrue(before.served.isEmpty())
    }
}
