package com.folzy.sonar.core.sync

import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.Test

// Гонки синка (ревью A4): лайк из интерфейса параллельно с приёмом чужих; выход из аккаунта посреди обмена.

class SyncRaceTest {
    private val rounds = 200
    private val foreignCount = 300
    private val uiLikes = 20

    /** Чужие лайки в виде пришедших строк: их поставило другое устройство и забрал сервер. */
    private fun foreignLikes(): List<SyncChange> = runBlocking {
        val server = MemorySyncServer()
        val other = StoreDevice("other")
        for (id in 1..foreignCount) other.library.toggleLike(testTrack(id))
        other.sync(server)
        server.pull(0).changes
    }

    private fun uiLikeRefs() = (0 until uiLikes).map { "sc:${9000 + it}" }

    /** Своя правка из потока интерфейса: [uiLikes] лайков подряд, пока [action] идёт на этом потоке. */
    private fun withUiLikes(device: StoreDevice, action: () -> Unit) {
        val start = CountDownLatch(1)
        val ui = thread {
            start.await()
            for (i in 0 until uiLikes) device.library.toggleLike(testTrack(9000 + i))
        }
        start.countDown()
        action()
        ui.join()
    }

    private fun assertNothingLost(device: StoreDevice) {
        val refs = device.likedRefs().toSet()
        assertEquals(foreignCount + uiLikes, device.likedRefs().size)
        assertTrue(refs.containsAll(uiLikeRefs()), "лайки из интерфейса потеряны")
        assertTrue(refs.containsAll((1..foreignCount).map { "sc:$it" }), "чужие лайки не дошли")
    }

    @Test
    fun uiLikeDuringEngineApplyOfForeignLikesIsNotLost() {
        val changes = foreignLikes()

        repeat(rounds) {
            val device = StoreDevice("phone")
            withUiLikes(device) { device.engine.apply(changes) }
            assertNothingLost(device)
        }
    }

    @Test
    fun uiLikeDuringAdapterBatchIsNotLost() {
        val changes = foreignLikes()

        repeat(rounds) {
            val device = StoreDevice("phone")
            val adapter = LikesSyncAdapter(device.library, device.playlists) { device.clock }
            withUiLikes(device) { adapter.applyBatch(changes, device.engine.journal) }
            assertNothingLost(device)
        }
    }

    @Test
    fun resetDuringExchangeLeavesNewJournalEmpty() = runBlocking {
        val dir = tempDir()
        val device = SyncDevice("phone", dir)
        device.likes.fill(1..2)
        val inPull = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transport = object : StubTransport() {
            override suspend fun pull(since: Long): SyncPullReply {
                inPull.complete(Unit)
                release.await()
                return SyncPullReply(7, listOf(SyncChange("like", "k9", jsonOf(9), 7)))
            }
        }

        val exchange = async(Dispatchers.Default) { device.engine.syncOnce(transport) }
        inPull.await()
        device.engine.reset() // выход из аккаунта, пока обмен ждёт ответ
        release.complete(Unit)
        val report = exchange.await()

        assertEquals(SyncReport(), report, "обмен, начатый до выхода, ничего не делает")
        assertFalse("k9" in device.likes.values, "пришедшее старого аккаунта не применено")
        assertEquals(0L, device.engine.journal.pulledRev)
        assertTrue(device.engine.journal.rows.isEmpty())
        val saved = assertNotNull(SyncJournal.decode(File(dir, "sync.json").readText()))
        assertEquals(0L, saved.pulledRev)
        assertTrue(saved.rows.isEmpty(), "в sync.json нет строк старого аккаунта")
    }

    @Test
    fun resetEngineDoesNotWriteTheSharedJournalFile() = runBlocking {
        val dir = tempDir()
        val device = SyncDevice("phone", dir)
        device.likes.fill(1..2)
        device.engine.scan()
        device.engine.reset()
        val file = File(dir, "sync.json")
        val afterReset = file.readText()
        val server = MemorySyncServer()
        device.likes.fill(3..4)

        assertEquals(0, device.engine.scan())
        assertEquals(0, device.engine.scan(allowMassDelete = true))
        assertEquals(SyncReport(), device.engine.syncOnce(server))
        assertEquals(SyncReport(), device.engine.sendAll(server))
        assertEquals(0, device.engine.takeAll(server))
        assertEquals(0, device.engine.apply(listOf(SyncChange("like", "k9", jsonOf(9), 5))))
        assertEquals(0, device.engine.replayForeign())
        assertEquals(0, device.engine.fetchBlobs(server))
        device.engine.use("lan:pc")
        device.engine.markPushed(10)

        assertEquals(afterReset, file.readText(), "сброшенный движок sync.json не трогает")
        assertEquals(0, server.pushCalls, "и на сервер ничего не шлёт")
        assertFalse("k9" in device.likes.values)
    }

    @Test
    fun engineStartedAfterResetOnTheSameFileWorksAsUsual() = runBlocking {
        val dir = tempDir()
        val old = SyncDevice("phone", dir)
        old.engine.reset()
        val device = SyncDevice("phone", dir, settings = old.settings, likes = old.likes)
        device.likes.fill(1..2)

        val report = device.engine.syncOnce(MemorySyncServer())

        assertEquals(2, report.pushed)
    }

    @Test
    fun unlikeDuringApplyOfTheSameBatchIsSentAfterTheScan() {
        val device = SyncDevice("phone", tempDir())
        var missed = 0
        device.engine.onMissedLocalChange = { missed++ }
        // с ПК пришёл лайк k1; пока пачка применяется, человек его снял — хранилище уже без k1, уведомление пропущено
        device.likes.finish = {
            device.likes.values.remove("k1")
            assertTrue(device.engine.deferLocalChange())
            emptySet()
        }

        device.engine.apply(listOf(SyncChange("like", "k1", jsonOf(1), rev = 5)))

        assertEquals(1, missed, "после приёма движок просит сверку")
        assertEquals(1, device.engine.scan(), "расхождение журнала с хранилищем найдено")
        val ops = device.engine.pendingOps().ops
        assertEquals(listOf("k1"), ops.map { it.key })
        assertEquals(JsonNull, ops.single().value, "снятие лайка уходит на сервер")
    }

    @Test
    fun editDuringRestoreOfBlockedRowsIsSentAfterTheScan() {
        val device = SyncDevice("phone", tempDir())
        device.likes.fill(0..59)
        device.engine.scan()
        device.engine.markPushed(device.engine.pendingOps().upto)
        device.engine.onMissedLocalChange = {}
        // человек поправил значение уже возвращённой строки, пока защита от массового удаления возвращает остальные
        val restored = mutableListOf<String>()
        device.likes.accepts = { change ->
            restored += change.key
            if (restored.size == 60) {
                device.likes.values[restored.first()] = jsonOf(999)
                assertTrue(device.engine.deferLocalChange())
            }
            true
        }
        device.likes.values.clear() // «хранилище не загрузилось»: пропало разом всё

        device.engine.scan()
        val victim = restored.first()
        device.likes.accepts = { true }

        assertEquals(1, device.engine.scan(), "правка при возврате не затёрта снимком")
        assertEquals(listOf(victim), device.engine.pendingOps().ops.map { it.key })
    }
}
