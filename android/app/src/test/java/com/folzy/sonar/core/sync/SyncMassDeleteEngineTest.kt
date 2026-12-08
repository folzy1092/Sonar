package com.folzy.sonar.core.sync

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.Test

// Порт `SyncMassDeleteEngineTests` (ios/SonarTests/SyncMassDeleteTests.swift): защита от массового удаления на уровне движка.

class SyncMassDeleteEngineTest {
    private var clock = 1_800_000_000_000L

    private fun engineOf(adapter: MapAdapter) =
        SyncEngine("dev", listOf(adapter), blobDir = tempDir(), now = { clock }, retryPauseMs = 0)

    /** Сервер подтвердил всё, но на pull вернул живой лайк с большим `rev` (кто-то вернул его с другого устройства). */
    private class ResurrectingTransport(private val revived: SyncChange) : StubTransport() {
        override suspend fun pull(since: Long) = SyncPullReply(revived.rev, listOf(revived))
    }

    // (а) лайки возвращаются в хранилище, дальше одиночные удаления уходят
    @Test
    fun blockedLikesComeBackToStoreAndNextSingleUnlikeIsSent() = runBlocking {
        val adapter = MapAdapter("like").apply { fill(0..99) }
        val engine = engineOf(adapter)
        val server = StubTransport()
        engine.syncOnce(server)

        adapter.keep(60..99) // «загрузилось неполным»
        assertEquals(40, adapter.values.size)
        val report = engine.syncOnce(server)

        assertEquals(0, report.pushed)
        assertEquals(0, server.deletions, "массовое удаление не ушло")
        assertEquals(100, adapter.values.size, "лайки вернулись в хранилище из журнала")
        assertEquals(listOf(60), adapter.batches, "одним вызовом, не по штуке")
        assertEquals(0, engine.scan(), "журнал и хранилище снова совпадают — следующий scan пропажи не видит")
        assertFalse(true in server.pushFlags, "обычный обмен флаг не шлёт")

        adapter.values.remove("k5") // одиночное снятие
        engine.syncOnce(server)
        assertEquals(1, server.deletions, "защита разовая: одиночное удаление лайка ушло")
        assertEquals(99, adapter.values.size)
    }

    // (б) защита — только у like
    @Test
    fun massDeleteOfPlaylistItemsIsSentWithoutBlock() = runBlocking {
        val adapter = MapAdapter("playlist_item").apply { fill(0..99) }
        val engine = engineOf(adapter)
        val server = StubTransport()
        engine.syncOnce(server)

        adapter.keep(80..99) // удалили плейлист на 80 треков
        val report = engine.syncOnce(server)

        assertEquals(80, report.pushed)
        assertEquals(80, server.deletions)
        assertEquals(20, adapter.values.size, "ничего не возвращалось")
    }

    // (в) явное массовое действие: окно 10 минут
    @Test
    fun allowMassDeleteOpensTenMinuteWindow() = runBlocking {
        val adapter = MapAdapter("like").apply { fill(0..99) }
        val engine = engineOf(adapter)
        val server = StubTransport()
        engine.syncOnce(server)

        engine.allowMassDelete()
        adapter.keep(60..99)
        clock += 9 * 60 * 1000 // окно ещё открыто
        engine.syncOnce(server)
        assertEquals(60, server.deletions, "в окне удаления лайков ушли")
        assertEquals(true, server.pushFlags.last(), "push в окне несёт allow_mass_delete")

        // после окна — снова блок
        clock += 2 * 60 * 1000
        adapter.fill(100..159)
        engine.syncOnce(server)
        adapter.keep(120..159)
        engine.syncOnce(server)
        assertEquals(60, server.deletions, "после окна массовое удаление снова не уходит")
        assertEquals(100, adapter.values.size, "и лайки вернулись")
        assertEquals(false, server.pushFlags.last())
    }

    // (г) сервер подтвердил удаление, но на pull вернул живой лайк с большим rev — он снова в хранилище
    @Test
    fun serverReturningLiveLikeAfterConfirmedDeleteLandsInStore() = runBlocking {
        val adapter = MapAdapter("like").apply { fill(1..1) }
        val engine = engineOf(adapter)
        engine.syncOnce(StubTransport())
        adapter.values.clear() // снят
        val revived = SyncChange("like", "k1", jsonOf(1), rev = 1000)

        engine.syncOnce(ResurrectingTransport(revived))

        assertEquals(jsonOf(1), adapter.values["k1"], "живой лайк с большим rev победил подтверждённое удаление")
    }

    @Test
    fun sendAllAllowsMassDeleteAndSendsFlag() = runBlocking {
        val adapter = MapAdapter("like").apply { fill(0..99) }
        val engine = engineOf(adapter)
        val server = StubTransport()
        engine.syncOnce(server)

        adapter.keep(60..99)
        engine.sendAll(server)

        assertEquals(60, server.deletions, "человек сам велел — удаления ушли")
        assertEquals(true, server.pushFlags.last(), "push «Отправить на сервер» несёт allow_mass_delete")
    }

    @Test
    fun explicitAllowOnScanSkipsProtection() {
        val adapter = MapAdapter("like").apply { fill(0..99) }
        val engine = engineOf(adapter)
        engine.scan()
        engine.markPushed(engine.pendingOps().upto)

        adapter.keep(60..99)

        assertEquals(60, engine.scan(allowMassDelete = true))
        assertEquals(40, adapter.values.size)
    }

    @Test
    fun chunksReserveRoomForMassDeleteFlag() {
        // тело с флагом: `{"ops":[` + `]}` + `,"allow_mass_delete":true` — запас обязан покрывать эту часть
        val envelope = pushBodySize(emptyList(), allowMassDelete = true)
        assertTrue(SyncEngine.PUSH_ENVELOPE_BYTES >= envelope, "запас не короче служебной части тела с флагом")

        // лимит подобран так, что при запасе 16 пачка из 10 штук даёт тело больше лимита, а с нынешним запасом — укладывается
        val ops = (100 until 150).map { SyncOp("d:like:k$it:$it", "like", "k$it", JsonNull, 1, it.toLong()) }
        val opBytes = pushBodySize(listOf(ops[0])) - pushBodySize(emptyList())
        val size = opBytes + 1 // операция + запятая
        val limit = 16 + 10 * size
        val parts = SyncEngine.chunks(ops, SyncOp.serializer(), maxBytes = limit)

        assertTrue(parts.size > 1)
        for (part in parts) assertTrue(pushBodySize(part, allowMassDelete = true) <= limit)
    }
}
