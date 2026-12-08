package com.folzy.sonar.core.history

import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Те же случаи, что `LibraryHistoryTests.swift` (раздел «История») и `StatsTests.swift` (`PlayHistory` ↔ `PlayLog`). */
class PlayHistoryTest {
    private lateinit var dir: java.io.File
    private var clock = 1_000_000_000_000L

    @Before
    fun setUp() {
        dir = tempDir()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun history(log: PlayLog? = null, writer: Executor = directWriter) =
        PlayHistory(java.io.File(dir, "history.json"), now = { clock }, writer = writer, log = log)

    @Test
    fun recentIsUniqueNewestFirstCappedAndPersisted() {
        val history = history()
        history.record(makeTrack("sc:1", "A"))
        history.record(makeTrack("sc:2", "B"))
        history.record(makeTrack("sc:1", "A"))
        assertEquals(listOf("sc:1", "sc:2"), history.recent.value.map { it.ref })

        for (i in 0 until 150) history.record(makeTrack("sc:x$i", "A"))

        assertEquals(PlayHistory.RECENT_LIMIT, history.recent.value.size)
        assertEquals("sc:x149", history.recent.value.first().ref)
        assertEquals(history.recent.value.map { it.ref }, history().recent.value.map { it.ref })
    }

    @Test
    fun endedWritesFinishedOrSkipAndReturnsReward() {
        val history = history()
        val track = makeTrack("sc:1", "A", durationMs = 200_000)

        assertEquals(1.0, history.ended(track, 190_000, manualSkip = false))
        assertEquals(listOf("sc:1"), history.finishedRefs(5))

        assertEquals(-1.0, history.ended(track, 10_000, manualSkip = true))
        assertEquals(PlaySignal.Kind.Skip, history.signals.last().kind)
        assertEquals(1.0, history.signals.last().weight)

        // не вручную и не дослушан — ничего
        val count = history.signals.size
        assertEquals(0.0, history.ended(track, 60_000, manualSkip = false))
        assertEquals(count, history.signals.size)

        // лайк меняет оценку для волны, но в историю пишется сам исход
        assertEquals(1.5, history.ended(track, 10_000, manualSkip = true, liked = true))
        assertEquals(PlaySignal.Kind.Skip, history.signals.last().kind)
    }

    @Test
    fun softSkipWritesWeightOfPenalty() {
        val history = history()
        history.ended(makeTrack("sc:1", "A"), 60_000, manualSkip = true)

        assertEquals(0.4, history.signals.last().weight)
    }

    @Test
    fun skippedIgnoresNonNegativeReward() {
        val history = history()
        history.skipped(makeTrack("sc:1", "A"), reward = 0.0)

        assertTrue(history.signals.isEmpty())
    }

    @Test
    fun playedRefsWindow() {
        val history = history()
        history.record(makeTrack("sc:old", "A"))
        clock += 10 * DAY_MS
        history.record(makeTrack("sc:new", "A"))

        assertEquals(setOf("sc:new"), history.playedRefs(withinDays = 7.0))
        assertEquals(setOf("sc:old", "sc:new"), history.playedRefs(withinDays = 30.0))
        assertEquals(setOf("sc:old", "sc:new"), history.allPlayedRefs())
    }

    @Test
    fun finishedRefsAreUniqueNewestFirstAndLimited() {
        val history = history()
        for (ref in listOf("sc:1", "sc:2", "sc:1", "sc:3")) history.finished(makeTrack(ref, "A"))

        assertEquals(listOf("sc:3", "sc:1", "sc:2"), history.finishedRefs(10))
        assertEquals(listOf("sc:3", "sc:1"), history.finishedRefs(2))
    }

    @Test
    fun oldSignalsAreDroppedAndCountIsCapped() {
        val history = history(writer = Executor { }) // тысячи записей — без записи на диск
        history.record(makeTrack("sc:old", "A"))
        clock += 200 * DAY_MS
        history.record(makeTrack("sc:new", "A"))

        assertEquals(listOf("sc:new"), history.signals.map { it.ref })

        for (i in 0 until PlayHistory.SIGNAL_LIMIT + 10) history.finished(makeTrack("sc:$i", "A"))
        assertEquals(PlayHistory.SIGNAL_LIMIT, history.signals.size)
    }

    @Test
    fun removeRecentKeepsSignals() {
        val history = history()
        history.record(makeTrack("sc:1", "A"))
        history.removeRecent("sc:1")

        assertTrue(history.recent.value.isEmpty())
        assertEquals(1, history.signals.size)
        assertTrue(history().recent.value.isEmpty())
    }

    @Test
    fun clearEmptiesHistoryAndLog() {
        val log = PlayLog(java.io.File(dir, "plays.json"), writer = directWriter)
        val history = history(log)
        history.record(makeTrack("sc:1", "A"))
        history.clear()

        assertTrue(history.recent.value.isEmpty())
        assertTrue(history.signals.isEmpty())
        assertTrue(log.rows.isEmpty())
        assertTrue(history().signals.isEmpty())
    }

    @Test
    fun recordAndEndedFeedLog() {
        val log = PlayLog(java.io.File(dir, "plays.json"), writer = directWriter)
        val history = history(log)
        val track = makeTrack("ym:5", "Gamma", durationMs = 40_000)

        history.record(track)
        assertEquals(20_000, log.rows.first().ms) // порог — половина короткого трека

        history.ended(track, 40_000, manualSkip = false)
        assertEquals(40_000, log.rows.first().ms)
    }

    @Test
    fun onChangeFiresOnWrites() {
        val history = history()
        var calls = 0
        history.onChange = { calls += 1 }
        history.record(makeTrack("sc:1", "A"))
        history.finished(makeTrack("sc:1", "A"))
        history.clear()

        assertEquals(3, calls)
    }

    @Test
    fun brokenFileStartsEmpty() {
        java.io.File(dir, "history.json").writeText("{не json")

        assertTrue(history().signals.isEmpty())
    }

    @Test
    fun fileKeepsSignalKeysLikeIos() {
        val history = history()
        history.record(makeTrack("sc:1", "A"))

        val text = java.io.File(dir, "history.json").readText()
        assertTrue(text.contains("\"kind\":\"play\""), text)
        assertTrue(text.contains("\"signals\""), text)
        assertFalse(text.contains("null"))
    }
}
