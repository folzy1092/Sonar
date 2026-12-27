package com.folzy.sonar.core.history

import com.folzy.sonar.core.account.ServerAddress
import java.io.File
import java.util.concurrent.Executor
import kotlin.test.*
import org.junit.Test

class ListeningOwnerTest {
    private var base = ServerAddress.DEFAULT
    private var user: String? = "A"
    private var epoch = 1L
    private val one = makeTrack("one", "One")
    private val two = makeTrack("two", "Two")
    private val guest = makeTrack("guest", "Guest")

    private fun open(dir: File, writer: Executor = directWriter): PlayHistory {
        val log = PlayLog(File(dir, "log"), writer, owner = { PlayLog.profileKey(base, user) })
        return PlayHistory(File(dir, "history"), { 8000L }, writer, log, generation = { epoch })
    }

    @Test fun previouslyIdentifiedPlaysStayOnTheirOwnServerAndUnownedDataIsNeverAssigned() {
        val dir = tempDir()
        try {
            val legacy = PlayLog(File(dir, "log"), directWriter, owner = { user })
            legacy.started(one, 0, 20)
            user = null
            val legacyHistory = PlayHistory(File(dir, "history"), { 5000 }, directWriter, legacy)
            legacyHistory.record(two)
            val history = open(dir)
            val log = history.log!!
            assertTrue(log.rows.isEmpty())
            assertTrue(history.recent.value.isEmpty())
            assertTrue(history.signals.isEmpty())
            history.record(guest)
            user = "A"
            assertEquals(listOf(one.ref), log.rows.map { it.ref })
            assertTrue(history.signals.isEmpty())
            history.record(one)
            user = "B"
            assertTrue(history.recent.value.isEmpty())
            assertTrue(log.rows.isEmpty())
            user = "A"
            base = "https://second.invalid/api"
            assertTrue(log.rows.isEmpty())
            assertTrue(history.signals.isEmpty())
            history.record(two)
            base = ServerAddress.DEFAULT
            val reboot = open(dir)
            assertEquals(listOf(one, one), reboot.log!!.rows.map { reboot.log!!.tracks.getValue(it.ref) })
            assertEquals(listOf(one), reboot.recent.value)
            user = null
            assertEquals(listOf(guest), reboot.recent.value)
            assertEquals(setOf(guest.ref), reboot.allPlayedRefs())
            reboot.clear()
            assertTrue(open(dir).recent.value.isEmpty())
            user = "A"
            assertEquals(setOf(one.ref), open(dir).allPlayedRefs())
            assertTrue(File(dir, "history").readText().contains(two.title))
            assertTrue(File(dir, "log").readText().contains(two.title))
        } finally { dir.deleteRecursively() }
    }

    @Test fun recommendationVersionTracksCorrectionsAndClearAcrossRestartButNotNormalPlays() {
        val dir = tempDir()
        try {
            val history = open(dir)
            val log = history.log!!
            val initial = log.source(epoch)
            history.record(one)
            assertEquals(initial, log.source(epoch))
            assertTrue(log.adjust(0, 1, log.rows.single(), 30000, true, 80000))
            val edited = log.source(epoch)
            assertNotEquals(initial, edited)
            assertEquals(edited, open(dir).log!!.source(epoch))
            user = "B"
            assertNotEquals(edited, log.source(epoch))
            user = "A"
            assertEquals(edited, log.source(epoch))
            history.clear()
            assertNotEquals(edited, open(dir).log!!.source(epoch))
        } finally { dir.deleteRecursively() }
    }

    @Test fun delayedWriteAndLateMeterCannotCrossAtoBtoAOrServerBoundary() {
        val dir = tempDir()
        try {
            val pending = mutableListOf<Runnable>()
            val history = open(dir, Executor { pending.add(it) })
            val recorder = ListeningRecorder(history, { false }, { false })
            recorder.begin(one, 32000, 32000)
            val old = history.owner()
            val fromA = history.log!!.rows.single()
            assertTrue(history.log!!.adjust(0, 1, fromA, 21000, true, 80000))
            user = "B"
            epoch++
            assertNull(recorder.end(manualSkip = true))
            assertTrue(history.log!!.rows.isEmpty())
            assertTrue(history.signals.isEmpty())
            history.record(two)
            user = "A"
            epoch++
            history.recordFor(old, two, emptyList())
            assertNull(history.endFor(old, one, 198000, false, false, false, emptyList()))
            assertEquals(listOf(one), history.recent.value)
            assertTrue(history.signals.isEmpty())
            assertEquals(21000, history.log!!.rows.single().ms)
            for (task in pending) task.run()
            val again = open(dir)
            assertTrue(again.taste(emptyList()).plays.isEmpty())
            assertEquals(21000, again.log!!.rows.single().ms)
            user = "B"
            assertEquals(setOf(two.ref), again.allPlayedRefs())
            assertEquals(listOf(two), again.recent.value)
            val delayed = ListeningRecorder(again, { false }, { false })
            delayed.begin(one, 29000, 29000)
            base = "https://other.invalid/api"
            delayed.tick(one, 30000, true)
            assertNull(delayed.end(true))
            assertTrue(again.log!!.rows.isEmpty())
            assertTrue(again.signals.isEmpty())
        } finally { dir.deleteRecursively() }
    }
}
