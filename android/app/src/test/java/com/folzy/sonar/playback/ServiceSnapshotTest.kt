package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Before
import org.junit.Test

// Восстановление при запуске сервиса: ждущие команды выполняются только после того, как очередь поднята (RELIABILITY_7 п.7).
class ServiceSnapshotTest {
    private class FakeHost : SnapshotHost {
        override var tracks: List<Track> = emptyList()
        override var order: List<Int> = emptyList()
        override var origins = QueueOrigins()
        override var pos = 0
        override var shuffle = false
        override var ownRepeat = RepeatMode.Off
        override var context: String? = null
        override var snapshotAllowed = true
        override val wantsToPlay = false
        override val isIdleAndEmpty: Boolean get() = order.isEmpty()

        val events = CopyOnWriteArrayList<String>()

        var offset = 0L
        override fun snapshotPositionMs() = offset

        var previousExit: PlaybackExit? = null
        var restored: RestoredQueue? = null
        override fun applyRestored(queue: RestoredQueue, exit: PlaybackExit) {
            previousExit = exit
            restored = queue
            tracks = queue.tracks
            order = queue.order
            origins = queue.origins
            pos = queue.pos
            offset = queue.positionMs
            events += "restored"
        }

        override fun clearQueueForSignOut() {
            tracks = emptyList()
            order = emptyList()
            origins = QueueOrigins()
            offset = 0
            pos = 0
        }
    }

    private lateinit var root: File
    private lateinit var store: PlaybackSnapshotStore
    private val host = FakeHost()
    private val created = mutableListOf<ServiceSnapshot>()
    private val warnings = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        root = Files.createTempDirectory("service-snapshot").toFile()
        store = PlaybackSnapshotStore(File(root, "player"))
    }

    @After
    fun tearDown() {
        created.forEach { it.close() }
        root.deleteRecursively()
    }

    private fun service(mode: RestoreMode = RestoreMode.QUEUE,
        previousExit: (Long) -> PlaybackExit = { PlaybackExit.Unknown }, account: () -> String = { "u1" }) =
        ServiceSnapshot(
            host, store, CoroutineScope(Dispatchers.Unconfined), account, { mode }, { false }, { false },
            warn = { warnings += it }, previousExit = previousExit,
        ).also { created += it }

    private fun saveSnapshot() {
        val tracks = listOf(Track(ref = "sc:1", title = "a", artist = "x", durationMs = 100_000), Track(ref = "sc:2", title = "b", artist = "x", durationMs = 100_000))
        val snapshot = PlaybackSnapshot.build("u1", 1, 1, tracks, listOf(0, 1), 1, 5_000, false, RepeatMode.Off, null)!!
        assertTrue(store.save("u1", 1, PlaybackSnapshot.encode(snapshot)))
    }

    private fun restore(service: ServiceSnapshot) {
        val done = CountDownLatch(1)
        service.restoreAtStart {
            host.events += "attach"
            done.countDown()
        }
        assertTrue(done.await(5, TimeUnit.SECONDS), "onDone не вызван")
    }

    @Test
    fun hundredColdStartsAlternateAccountsWithoutReusingPositionOrOrigin() {
        val rows = List(2000) { Track(ref = "local:$it", title = "t$it", artist = "x", durationMs = 120000) }
        val reversed = rows.indices.reversed().toList()
        repeat(100) { n ->
            val user = "u${n % 2}"
            val seq = n + 1L
            val pos = 500 + n
            val raw = reversed[pos]
            val origin = if (n % 2 == 0) QueueOrigins(manual = setOf(raw)) else QueueOrigins(automatic = setOf(raw))
            val snapshot = PlaybackSnapshot.build(user, seq, seq, rows, reversed, pos, seq * 1000,
                true, RepeatMode.Off, null, origins = origin)!!
            assertTrue(store.save(user, seq, PlaybackSnapshot.encode(snapshot)))
            host.clearQueueForSignOut()
            host.events.clear()
            var ready = false
            var checks = 0
            val session = ServiceSnapshot(
                host, PlaybackSnapshotStore(File(root, "player")), CoroutineScope(Dispatchers.Unconfined),
                { user }, { RestoreMode.QUEUE }, { check(ready); checks++; true }, { true },
                warn = { warnings += it }, previousExit = { PlaybackExit.LowMemory },
                awaitLocalIndexes = { ready = true },
            )
            try {
                val done = CountDownLatch(1)
                session.restoreAtStart {
                    host.events += "attach"
                    session.close()
                    done.countDown()
                }
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertEquals(listOf("restored", "attach"), host.events)
                assertEquals(rows.size, checks)
                assertEquals(raw, host.order[host.pos])
                assertEquals(seq * 1000, host.offset)
                assertEquals(origin.manual, host.origins.manual)
                assertEquals(origin.automatic, host.origins.automatic)
                assertEquals(PlaybackExit.LowMemory, host.previousExit)
            } finally {
                session.close()
            }
        }
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun coldOfflineRestoreReadsEachFileOnceAndRetainsTheRightOccurrence() {
        val tracks = List(2000) { Track(ref = "sc:${it % 100}", title = "t$it", artist = "x", durationMs = 20000) }
        val snapshot = PlaybackSnapshot.build("u1", 1, 1, tracks, tracks.indices.toList(), 999, 8000,
            false, RepeatMode.Off, null, origins = QueueOrigins(manual = setOf(1000), automatic = setOf(1100)))!!
        assertTrue(store.save("u1", 1, PlaybackSnapshot.encode(snapshot)))
        val checked = mutableListOf<String>()
        val session = ServiceSnapshot(
            host, store, CoroutineScope(Dispatchers.Unconfined), { "u1" }, { RestoreMode.QUEUE },
            { checked += it; it == "sc:0" }, { true },
        ).also { created += it }
        restore(session)
        assertEquals(100, checked.size)
        assertEquals(1000, host.order[host.pos])
        assertEquals(0L, host.offset)
        assertEquals(setOf(1000), host.origins.manual)
        assertEquals(setOf(1100), host.origins.automatic)
    }

    @Test
    fun offlineRestoreDoesNotPruneBeforeBothIndexesAreReady() {
        saveSnapshot()
        var loaded = false
        val session = ServiceSnapshot(
            host, store, CoroutineScope(Dispatchers.Unconfined), { "u1" }, { RestoreMode.QUEUE },
            { check(loaded); it == "sc:2" }, { true },
            awaitLocalIndexes = { loaded = true },
        ).also { created += it }
        restore(session)
        assertTrue(loaded)
        assertEquals(listOf(1), host.order)
        assertEquals(5_000L, host.offset)
    }

    @Test
    fun currentOwnerIsCheckedAgainAfterColdIndexRead() {
        saveSnapshot()
        var owner = "u1"
        val session = ServiceSnapshot(
            host, store, CoroutineScope(Dispatchers.Unconfined), { owner }, { RestoreMode.QUEUE },
            { true }, { true }, awaitLocalIndexes = { owner = "u2" },
        ).also { created += it }
        restore(session)
        assertEquals(listOf("attach"), host.events)
    }

    @Test
    fun onlineRestoreDoesNotWaitForLargeDownloadIndexes() {
        saveSnapshot()
        val session = ServiceSnapshot(
            host, store, CoroutineScope(Dispatchers.Unconfined), { "u1" }, { RestoreMode.QUEUE },
            { false }, { false }, awaitLocalIndexes = { error("No offline filter") },
        ).also { created += it }
        restore(session)
        assertEquals(listOf(0, 1), host.order)
    }

    @Test
    fun restartInsideRoomRestoresPersonalOccurrenceAndTimeOnly() {
        val personal = listOf("sc:1", "sc:2", "sc:1").map { Track(it, "A", "B", durationMs = 100_000) }
        host.tracks = personal
        host.order = listOf(1, 0, 2)
        host.pos = 2
        host.offset = 22_501
        host.context = "Personal"
        val before = service()
        before.flush()
        host.snapshotAllowed = false
        host.tracks = listOf(Track("sc:8", "Room", "Guest", durationMs = 100_000))
        host.context = "room:r1"
        host.pos = 0
        host.order = listOf(0)
        host.offset = 1_300
        before.onPublish()
        before.flush()
        val saved = CountDownLatch(1)
        store.enqueue { saved.countDown() }
        assertTrue(saved.await(5, TimeUnit.SECONDS))
        before.close()
        host.clearQueueForSignOut()
        host.snapshotAllowed = true
        restore(service())
        assertEquals(listOf(1, 0, 2), host.order)
        assertEquals(personal.map { it.ref }, host.tracks.map { it.ref })
        assertEquals(2, host.pos)
        assertEquals(22_501L, host.offset)
        assertEquals(listOf("restored", "attach"), host.events)
        // Сразу после перезапуска вошли в другую комнату. Повторный выход не возвращает очередь дважды.
        val restored = checkNotNull(host.restored)
        assertEquals("Personal", restored.context)
        val room = ServiceRoom()
        room.remember("u1", 2, restored)
        room.end()
        assertEquals(restored, room.takePersonal("u1", 2))
        assertEquals(null, room.takePersonal("u1", 2))
    }

    @Test
    fun memoryPressureRestoresExactlyThePausedPositionBeforeAllowingCommands() {
        saveSnapshot()
        restore(service(previousExit = { if (it == 1L) PlaybackExit.LowMemory else PlaybackExit.Other }))
        assertEquals(PlaybackExit.LowMemory, host.previousExit)
        assertEquals(listOf("restored", "attach"), host.events)
        assertEquals(5000L, host.offset)
        assertEquals(false, host.wantsToPlay)
    }

    @Test
    fun unavailableExitHistoryCannotPreventRecovery() {
        saveSnapshot()
        restore(service(previousExit = { throw SecurityException() }))
        assertEquals(PlaybackExit.Unknown, host.previousExit)
        assertEquals(listOf("restored", "attach"), host.events)
        assertEquals(5000L, host.offset)
    }

    @Test
    fun distinguishUserAndSystemOnlyWhenTheExitBelongsToTheSnapshot() {
        fun cause(api: Int, reason: Int, at: Long = 20L) = PlaybackExit.classify(api, reason, at, 10L, 30L)
        assertEquals(PlaybackExit.UserRequested, cause(34, 10))
        assertEquals(PlaybackExit.UserOrUpdate, cause(33, 10))
        assertEquals(PlaybackExit.LowMemory, cause(30, 3))
        assertEquals(PlaybackExit.Other, cause(37, 11))
        assertEquals(PlaybackExit.Other, cause(34, 2))
        assertEquals(PlaybackExit.Unknown, cause(29, 3))
        assertEquals(PlaybackExit.Unknown, cause(34, 10, 9L))
        assertEquals(PlaybackExit.Unknown, cause(34, 3, 30L))
    }

    @Test
    fun privatePlaybackDoesNotReplacePublicSnapshotOrPublishDeferredWrites() {
        saveSnapshot()
        val player = service()
        val release = CountDownLatch(1)
        val complete = CountDownLatch(1)
        store.enqueue { release.await(5, TimeUnit.SECONDS) }
        try {
            host.tracks = listOf(Track("sc:8", "До", "A", durationMs = 100_000))
            host.order = listOf(0)
            player.flush()
            privateListening.set(true)
            host.tracks = listOf(Track("sc:9", "Скрыто", "B", durationMs = 100_000))
            player.onPublish()
            player.flush()
            privateListening.set(false)
            release.countDown()
            store.enqueue { complete.countDown() }
            assertTrue(complete.await(5, TimeUnit.SECONDS))
            assertEquals(1L, store.currentSeq("u1"))
            val before = PlaybackSnapshot.parse(store.load("u1").cur, "u1")!!
            assertEquals("sc:2", before.tracks[before.order[before.pos]].ref)
        } finally {
            release.countDown()
            privateListening.set(false)
        }
    }

    @Test
    fun queuedWriteAndRestoreCannotCrossAnAccountSwitch() {
        saveSnapshot()
        var owner = "u1"
        val session = service(account = { owner })
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val staleReadDone = CountDownLatch(1)
        store.enqueue {
            blocked.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            session.restoreAtStart { staleReadDone.countDown() }
            host.tracks = listOf(Track("sc:1", "First", "A", durationMs = 100_000))
            host.order = listOf(0)
            host.offset = 42_000
            session.flush()
            session.forgetForSignOut()
            owner = "u2"
            // Тот же ref у другого слушателя, другая позиция и порядок.
            val fresh = Track("sc:1", "Second", "B", durationMs = 100_000)
            host.tracks = listOf(fresh, fresh)
            host.order = listOf(1, 0)
            host.offset = 17_000
            host.origins = QueueOrigins(manual = setOf(0))
            session.flush()
            host.clearQueueForSignOut()
        } finally {
            release.countDown()
        }
        restore(session)
        assertTrue(staleReadDone.await(5, TimeUnit.SECONDS))
        assertEquals(false, store.hasSnapshot("u1"))
        assertEquals(listOf("restored", "attach"), host.events)
        assertEquals(listOf("Second", "Second"), host.tracks.map { it.title })
        assertEquals(17_000L, host.offset)
        assertEquals(listOf(1,0), host.order)
        assertEquals(setOf(0), host.origins.manual)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun queueIsRestoredBeforeWaitingCommandsRun() {
        saveSnapshot()
        restore(service())

        assertEquals(listOf("restored", "attach"), host.events)
        assertEquals(1, host.pos)
        assertEquals(2, host.order.size)
    }

    @Test
    fun commandsAreReleasedWhenThereIsNothingToRestore() {
        restore(service())
        assertEquals(listOf("attach"), host.events)
    }

    @Test
    fun noneModeReleasesCommandsAndWipesSnapshot() {
        saveSnapshot()
        restore(service(RestoreMode.NONE))

        assertEquals(listOf("attach"), host.events)
        assertEquals(false, store.hasSnapshot("u1"))
    }

    @Test
    fun queueStartedByHumanIsNotOverwrittenByRestore() {
        saveSnapshot()
        host.order = listOf(0)
        host.tracks = listOf(Track(ref = "sc:9", title = "own", artist = "x"))
        restore(service())

        assertEquals(listOf("attach"), host.events)
        assertEquals(listOf("sc:9"), host.tracks.map { it.ref })
    }

    @Test
    fun accountThatThrowsStillReleasesCommandsExactlyOnce() {
        saveSnapshot()
        restore(service(account = { throw IllegalStateException("keystore") }))

        assertEquals(listOf("attach"), host.events)
        assertTrue(warnings.single().contains("IllegalStateException"))
    }

    @Test
    fun snapshotIsNotAppliedWhenAccountChangedWhileReading() {
        saveSnapshot()
        var calls = 0
        // первый вызов — чтение под u1, дальше уже вошёл u2
        restore(service(account = { if (calls++ == 0) "u1" else "u2" }))

        assertEquals(listOf("attach"), host.events)
        assertTrue(host.order.isEmpty())
    }

    @Test
    fun signOutAndReturnToSameIdBeforeAttachDiscardsOldRestore() {
        saveSnapshot()
        val original = PlaybackCommands.poster
        try {
            PlaybackCommands.poster = { it() }
            var first = true
            restore(service(account = {
                if (first) {
                    first = false
                    PlaybackCommands.forgetQueue()
                    PlaybackCommands.adoptAccount()
                }
                "u1"
            }))
        } finally {
            PlaybackCommands.poster = original
        }
        assertEquals(listOf("attach"), host.events)
        assertTrue(host.order.isEmpty())
    }

    @Test
    fun lateRestoreCannotClearAnotherLoginBeforeTheServiceAttaches() {
        saveSnapshot()
        val original = PlaybackCommands.poster
        try {
            PlaybackCommands.poster = { it() }
            // На входе в фоновое чтение уже другой владелец. Старый режим «Ничего»
            // не вправе очистить его очередь, даже если проставить её в сервис и так нельзя.
            restore(service(RestoreMode.NONE, account = {
                PlaybackCommands.adoptAccount()
                "u1"
            }))
        } finally {
            PlaybackCommands.poster = original
        }
        assertEquals(listOf("attach"), host.events)
        assertEquals(1L, store.currentSeq("u1"))
    }

    @Test
    fun adoptingFromLocalErasesLocalSnapshotAndWritesUnderNewAccount() {
        val tracks = listOf(Track(ref = "sc:1", title = "a", artist = "x", durationMs = 100_000))
        val local = PlaybackSnapshot.build("local", 1, 1, tracks, listOf(0), 0, 0, false, RepeatMode.Off, null)!!
        assertTrue(store.save("local", 1, PlaybackSnapshot.encode(local)))
        host.tracks = tracks
        host.order = listOf(0)
        val service = service()

        service.adoptFrom("local")
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && (store.hasSnapshot("local") || !store.hasSnapshot("u1"))) Thread.sleep(20)

        assertEquals(false, store.hasSnapshot("local"))
        assertEquals(true, store.hasSnapshot("u1"))
    }

    @Test
    fun adoptingWhileIoIsBusyUsesTheDestinationSequenceEvenAfterClockRollback() {
        val future = 9_000_000_000_000L
        val first = Track(ref = "sc:old", title = "Старый", artist = "A")
        val prior = PlaybackSnapshot.build("u1", future, 1, listOf(first), listOf(0), 0, 0, false, RepeatMode.Off, null)!!
        assertTrue(store.save("u1", future, PlaybackSnapshot.encode(prior)))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callingThread = Thread.currentThread()
        val service = service(account = {
            if (Thread.currentThread() !== callingThread && entered.count > 0L) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                "local"
            } else "u1"
        })
        val x = Track(ref = "sc:x", title = "X", artist = "B")
        val origins = QueueOrigins(manual = setOf(1), automatic = setOf(0))
        service.restoreAtStart()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            host.tracks = listOf(x, x)
            host.order = listOf(1, 0)
            host.pos = 1
            host.origins = origins
            service.flush() // ещё одна задача записи перед сменой поколения
            service.adoptFrom("local")
            host.tracks = emptyList()
            host.order = emptyList()
            host.origins = QueueOrigins()
        } finally {
            release.countDown()
        }
        restore(service)
        assertTrue(requireNotNull(store.currentSeq("u1")) > future)
        assertEquals(listOf("sc:x", "sc:x"), host.tracks.map { it.ref })
        assertEquals(listOf(1, 0), host.order)
        assertEquals(1, host.pos)
        assertEquals(origins, host.origins)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun restoreGateAppliesOnlyForSameAccountAndGeneration() {
        assertTrue(RestoreGate.canApply("u1", "u1", 0, 0, true))
        assertEquals(false, RestoreGate.canApply("u1", "u2", 0, 0, true))
        assertEquals(false, RestoreGate.canApply("u1", "u1", 0, 1, true))
        assertEquals(false, RestoreGate.canApply("u1", "u1", 0, 0, false))
        assertEquals(false, RestoreGate.canApply(null, null, 0, 0, true))
    }
}
