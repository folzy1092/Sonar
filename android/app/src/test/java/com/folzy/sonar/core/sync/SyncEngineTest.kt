package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

// Порт `ios/SonarTests/SyncTests.swift` (устройства, конфликты, журнал на диске, прослушивания) на `MemorySyncServer`.

class SyncEngineTest {
    private fun device(id: String, dir: File = tempDir()) = SyncDevice(id, dir)

    private fun engineOf(adapter: MapAdapter, file: File? = null, plays: ((Long) -> List<PlayUpload>)? = null) =
        SyncEngine("dev", listOf(adapter), file = file, blobDir = tempDir(), plays = plays, retryPauseMs = 0)

    // --- журнал и очередь

    @Test
    fun emptyJournalScanFindsAllKeys() {
        val adapter = MapAdapter().apply { fill(0..2) }
        val engine = engineOf(adapter)

        assertEquals(3, engine.scan())
        assertEquals(3, engine.pendingCount)
        assertEquals(0, engine.scan(), "второй проход ничего нового не видит")
    }

    @Test
    fun markPushedLeavesTheRest() {
        val adapter = MapAdapter().apply { fill(0..4) }
        val engine = engineOf(adapter)
        engine.scan()

        val plan = engine.pendingOps(limit = 2)
        engine.markPushed(plan.upto)

        assertEquals(2, plan.ops.size)
        assertEquals(listOf("k2", "k3", "k4"), engine.pendingOps().ops.map { it.key })
    }

    @Test
    fun opIdsAreStableForRetriesAndJournalPersists() {
        val dir = tempDir()
        val a = SyncDevice("dev-1", dir)
        a.likes.values["sc:1"] = jsonOf(1)
        a.engine.scan()

        val first = a.engine.pendingOps()
        assertEquals(first, a.engine.pendingOps())
        val op = first.ops.single()
        assertEquals("dev-1:like:sc:1:1", op.opId)
        val json = SonarJson.parseToJsonElement(SonarJson.encodeToString(SyncOp.serializer(), op)).jsonObject
        assertEquals("like", json.getValue("type").jsonPrimitive.content)
        assertNotNull(json["client_ts"])
        assertNull(json["rev"], "локальный rev на сервер не едет")

        // перезапуск — журнал из файла, лишних операций нет
        val restarted = SyncDevice("dev-1", dir, settings = a.settings, likes = a.likes)
        assertEquals(0, restarted.engine.scan())
        assertEquals(first.ops.map { it.opId }, restarted.engine.pendingOps().ops.map { it.opId })
    }

    @Test
    fun journalFileIsWrittenAtomicallyAndBrokenFileMeansEmpty() {
        val dir = tempDir()
        val file = File(dir, "sync.json")
        val adapter = MapAdapter().apply { fill(0..1) }
        engineOf(adapter, file).scan()

        assertTrue(file.isFile)
        assertFalse(File(dir, "sync.json.tmp").exists(), "временный файл переименован")
        assertNotNull(SyncJournal.decode(file.readText()))

        file.writeText("не json")
        val broken = engineOf(MapAdapter(), file)
        assertTrue(broken.journal.rows.isEmpty())
        assertEquals(0, broken.pendingCount)
    }

    @Test
    fun resetForgetsJournalButKeepsStore() {
        val dir = tempDir()
        val a = SyncDevice("a", dir)
        a.likes.fill(1..1)
        a.engine.scan()

        a.engine.reset()

        assertEquals(0, a.engine.journal.rows.size)
        assertEquals(1, a.likes.values.size)
        // сброшенный движок мёртв; после входа в другой аккаунт — новый движок на том же файле, и всё уйдёт заново
        val next = SyncDevice("a", dir, settings = a.settings, likes = a.likes)
        assertEquals(0, next.engine.journal.rows.size, "журнал на диске пуст")
        assertEquals(1, next.engine.scan())
    }

    @Test
    fun useChangesTargetAndPersistsIt() {
        val dir = tempDir()
        val a = SyncDevice("a", dir)
        a.settings.fill(0..1)
        runBlocking { a.sync(MemorySyncServer()) }
        assertEquals(0, a.engine.pendingCount)

        a.engine.use("server")
        assertEquals(0, a.engine.pendingCount, "сервер — сторона по умолчанию")

        a.engine.use("lan:pc")

        assertEquals(2, a.engine.pendingCount, "новая сторона не видела ничего — всё уйдёт заново")
        assertEquals(0L, a.engine.journal.pulledRev)
        val again = SyncDevice("a", dir, settings = a.settings)
        assertEquals("lan:pc", again.engine.journal.target)
    }

    // --- обмен

    @Test
    fun syncOncePushesInBatchesAndMarksPushed() = runBlocking {
        val adapter = MapAdapter().apply { fill(0..1199) }
        val engine = engineOf(adapter)
        val server = MemorySyncServer()

        val report = engine.syncOnce(server)

        assertEquals(1200, report.pushed)
        assertEquals(0, engine.pendingCount)
        assertTrue(server.pushCalls >= 3, "по 500 за круг и не больше 16 КБ на тело: ${server.pushCalls}")
        assertEquals(jsonOf(1199), server.value("setting", "k1199"))
    }

    @Test
    fun syncOnceSplitsPushBySizeAndMovesCursor() = runBlocking {
        val adapter = MapAdapter()
        repeat(60) { adapter.values["k$it"] = JsonPrimitive("y".repeat(1000)) }
        val engine = engineOf(adapter)
        val transport = RecordingTransport()

        val report = engine.syncOnce(transport)

        assertEquals(60, report.pushed)
        assertEquals(60, transport.ops)
        assertTrue(transport.bodies.size > 1)
        assertTrue(transport.bodies.all { it <= SyncEngine.PUSH_BYTES }, "${transport.bodies}")
        assertTrue(engine.pendingOps().ops.isEmpty(), "всё отправлено, курсор на конце")
    }

    @Test
    fun pullMovesCursorToReplyRevEvenWithoutChanges() = runBlocking {
        val engine = engineOf(MapAdapter())
        val transport = object : StubTransport() {
            override suspend fun pull(since: Long) = SyncPullReply(9, emptyList())
        }

        engine.syncOnce(transport)

        assertEquals(9L, engine.journal.pulledRev)
    }

    @Test
    fun twoDevicesShareSettingsLikesAndDeletions() = runBlocking {
        val server = MemorySyncServer()
        val a = device("a")
        val b = device("b")
        a.settings.values["appearance.animations"] = JsonPrimitive(false)
        a.likes.fill(1..3)

        assertEquals(4, a.sync(server).pushed)
        assertEquals(0, a.sync(server).pushed, "своё вернулось с сервера и обратно не поехало")

        assertEquals(4, b.sync(server).pulled)
        assertEquals(a.likes.values, b.likes.values)
        assertEquals(JsonPrimitive(false), b.settings.values["appearance.animations"])
        assertEquals(0, b.sync(server).pushed, "чужое не отправляется обратно")

        // B снял лайк — A получает удаление
        b.likes.values.remove("k2")
        b.tick()
        b.sync(server)
        a.sync(server)
        assertEquals(setOf("k1", "k3"), a.likes.values.keys)
        assertEquals(0, a.sync(server).pushed)
    }

    @Test
    fun ownPendingChangeBeatsIncomingAndLaterSettingWins() = runBlocking {
        val server = MemorySyncServer()
        val a = device("a")
        val b = device("b")
        b.clock = a.clock + 5
        a.settings.values["wave.mode"] = str("sad")
        a.sync(server)
        // B поменял то же позже, ещё не отправив
        b.settings.values["wave.mode"] = str("fun")
        b.sync(server)
        assertEquals(str("fun"), b.settings.values["wave.mode"], "своё неотправленное не затёрто")
        a.sync(server)
        assertEquals(str("fun"), a.settings.values["wave.mode"], "позднее победило")

        // A меняет с более ранним временем (часы отстают) — сервер оставляет позднее
        a.clock = b.clock - 1000
        a.settings.values["wave.mode"] = str("calm")
        a.sync(server)
        assertEquals(str("fun"), a.settings.values["wave.mode"], "раннее по client_ts проиграло")
    }

    @Test
    fun incomingChangeDoesNotOverwriteOwnPendingOne() = runBlocking {
        val adapter = MapAdapter().apply { values["x"] = jsonOf(1) }
        val engine = engineOf(adapter)
        engine.scan()

        val applied = engine.apply(listOf(SyncChange("setting", "x", jsonOf(2), rev = 5)))

        assertEquals(0, applied)
        assertEquals(jsonOf(1), adapter.values["x"])
        assertEquals(5L, engine.journal.pulledRev, "курсор идёт дальше, своё уйдёт следующей отправкой")
        assertEquals(1, engine.pendingCount)
    }

    @Test
    fun failedPushKeepsChangesPending() = runBlocking {
        val a = device("a")
        a.likes.fill(1..1)

        assertFailsWith<java.io.IOException> { a.sync(DownTransport()) }
        assertEquals(1, a.engine.pendingOps().ops.size, "не отправилось — осталось")

        val error = assertFailsWith<SyncError.Partial> { a.sync(PartialTransport()) }
        assertEquals(SyncError.Partial(applied = 0, sent = 1), error)
        assertEquals(1, a.engine.pendingOps().ops.size)

        assertEquals(1, a.sync(MemorySyncServer()).pushed)
    }

    @Test
    fun foreignRowsAreKeptAndNotDeleted() = runBlocking {
        val server = MemorySyncServer()
        // ПК прислал плейлист, лайк альбома и настройку-объект — телефон их не хранит
        server.push(
            listOf(
                SyncOp("pc:playlist:pl_1:1", "playlist", "pl_1", JsonObject(mapOf("name" to JsonPrimitive("ночь"))), 1, 1),
                SyncOp("pc:like:ymalb:9:2", "like", "ymalb:9", JsonObject(mapOf("kind" to JsonPrimitive("album"))), 1, 2),
                SyncOp("pc:setting:appearance.grid:3", "setting", "appearance.grid", JsonObject(mapOf("rate" to JsonPrimitive(1))), 1, 3),
            ),
        )
        val a = device("a")
        a.likes.accepts = { it.key != "ymalb:9" }
        a.settings.accepts = { it.value !is JsonObject }

        val report = a.sync(server)

        assertEquals(0, report.pulled, "ничего не применено")
        assertNotNull(a.engine.journal.value("playlist", "pl_1"), "лежит в журнале")
        assertEquals(0, a.sync(server).pushed, "чужое не превращается в удаление")
        assertEquals("album", server.value("like", "ymalb:9")?.jsonObject?.get("kind")?.jsonPrimitive?.content)
    }

    @Test
    fun replayForeignAppliesWhatStoreLearnedToKeep() {
        val adapter = MapAdapter().apply { accepts = { false } }
        val engine = engineOf(adapter)
        engine.apply(
            listOf(
                SyncChange("setting", "a", jsonOf(1), rev = 1),
                SyncChange("setting", "gone", JsonNull, rev = 2),
            ),
        )
        assertTrue(adapter.values.isEmpty())

        adapter.accepts = { true }

        assertEquals(1, engine.replayForeign(), "tombstone не воспроизводится")
        assertEquals(mapOf("a" to jsonOf(1)), adapter.values)
        assertEquals(0, engine.replayForeign(), "уже своё")
        assertEquals(0, engine.scan())
    }

    // --- адаптеры

    @Test
    fun expiredRowsAreDroppedWithoutTombstone() {
        val adapter = MapAdapter().apply {
            accepts = { false }
            expired = { key, _ -> key.key.startsWith("old") }
        }
        val engine = engineOf(adapter)
        engine.apply(listOf(SyncChange("setting", "old1", jsonOf(1), rev = 1), SyncChange("setting", "new1", jsonOf(2), rev = 2)))

        assertEquals(1, engine.scan())

        assertNull(engine.journal.value("setting", "old1"))
        assertNotNull(engine.journal.value("setting", "new1"))
        assertEquals(0, engine.pendingCount)
    }

    @Test
    fun storeWithoutKnownStateIsNotScannedButStillReceives() {
        val adapter = MapAdapter().apply {
            scannable = false
            fill(0..2)
        }
        val engine = engineOf(adapter)

        assertEquals(0, engine.scan())
        assertEquals(0, adapter.snapshots)
        assertEquals(1, engine.apply(listOf(SyncChange("setting", "in", jsonOf(7), rev = 1))))
        assertEquals(jsonOf(7), adapter.values["in"])
    }

    @Test
    fun finishApplyAdoptsRowsStoreAcceptedLater() {
        val adapter = MapAdapter().apply { accepts = { false } }
        val engine = engineOf(adapter)
        val late = SyncKey("setting", "late")
        engine.apply(listOf(SyncChange("setting", "late", jsonOf(1), rev = 1)))
        assertTrue(engine.journal.rows.getValue(late).foreign)

        adapter.finish = {
            adapter.values["late"] = jsonOf(1)
            setOf(late)
        }

        assertEquals(1, engine.apply(emptyList()))
        assertFalse(engine.journal.rows.getValue(late).foreign)
        assertEquals(0, engine.scan())
    }

    @Test
    fun applyingFlagIsOffAfterApplyAndBatchIsNotUsedForIncoming() {
        val adapter = MapAdapter().apply { fill(0..2) }
        val engine = engineOf(adapter)
        engine.scan()

        engine.apply(listOf(SyncChange("setting", "k9", jsonOf(9), rev = 1)))

        assertFalse(engine.isApplying)
        assertTrue(adapter.batches.isEmpty())
    }

    // --- прослушивания

    @Test
    fun retryOnlyUploadsChosenPendingCategory() = runBlocking {
        val server = MemorySyncServer()
        val played = mutableListOf(PlayUpload("sc:1", 1000, 200_000))
        val adapter = MapAdapter().apply { fill(0..2) }
        val engine = engineOf(adapter, plays = { since -> played.filter { it.playedAt > since } })
        engine.scan()
        assertEquals(3, engine.pendingCount)
        assertEquals(1, engine.pendingPlays)
        engine.retry(SyncEngine.PendingGroup.Plays, server)
        assertEquals(0, engine.pendingPlays)
        assertEquals(3, engine.pendingCount)
        played += PlayUpload("sc:2", 2000, 30_000)
        engine.retry(SyncEngine.PendingGroup.Library, server)
        assertEquals(0, engine.pendingCount)
        assertEquals(1, engine.pendingPlays)
        assertEquals(0L, engine.journal.pulledRev)
        assertEquals(1, server.playsCount)
    }

    @Test
    fun playsUploadOnceAndOnlyNewOnes() = runBlocking {
        val server = MemorySyncServer()
        val played = mutableListOf(PlayUpload("sc:1", playedAt = 1000, listenedMs = 200_000))
        val a = SyncDevice("a", tempDir(), plays = { since -> played.filter { it.playedAt > since } })

        assertEquals(1, a.sync(server).plays)
        assertEquals(0, a.sync(server).plays)
        played += PlayUpload("sc:2", playedAt = 2000, listenedMs = 30_000)
        assertEquals(1, a.sync(server).plays, "дослушанное ушло позже")
        assertEquals(2, server.playsCount)
        assertEquals(2000L, a.engine.journal.playsUploadedAt)
    }

    @Test
    fun playsAreNotSentWhenTransportDoesNotTakeThem() = runBlocking {
        val transport = object : StubTransport() {
            override val sendsPlays = false
        }
        val engine = engineOf(MapAdapter(), plays = { listOf(PlayUpload("sc:1", 1, 1)) })

        assertEquals(0, engine.syncOnce(transport).plays)
        assertTrue(transport.playRefs.isEmpty())
    }

    /** Пары прослушиваний с одной меткой `playedAt` не разрываются между пачками — иначе второе пропадёт. */
    @Test
    fun playsCutNeverSplitsSameTimestamp() = runBlocking {
        val filler = "c".repeat(2000)
        // по 7 в пачку; пары (6,7), (8,9)… делят метку, и граница 7 попадает ровно в пару
        val all = (0 until 20).map { PlayUpload("sc:$it", 1000L + (it / 2) * 10, 1, filler) }
        val engine = engineOf(MapAdapter(), plays = { since -> all.filter { it.playedAt > since } })
        val transport = StubTransport()

        val report = engine.syncOnce(transport)

        assertEquals(20, report.plays)
        assertEquals(all.map { it.ref }.toSet(), transport.playRefs.toSet(), "ни одно прослушивание не потерялось")
        assertEquals(20, transport.playRefs.size, "и не отправлено дважды")
    }

    @Test
    fun playsCutKeepsSeriesStartingAtSecondItem() = runBlocking {
        val filler = "c".repeat(2000)
        // серия с одной меткой — с индекса 1 по 7, граница пачки внутри неё
        val all = (0 until 20).map {
            val at = if (it == 0) 1000L else if (it <= 7) 2000L else 3000L + it * 10
            PlayUpload("sc:$it", at, 1, filler)
        }
        val engine = engineOf(MapAdapter(), plays = { since -> all.filter { it.playedAt > since } })
        val transport = StubTransport()

        engine.syncOnce(transport)

        assertEquals(all.map { it.ref }.toSet(), transport.playRefs.toSet(), "серия со второго элемента пачки не теряется")
        assertEquals(20, transport.playRefs.size)
    }

    // --- пачки

    @Test
    fun chunksStayUnderLimitAndKeepOrder() {
        val ops = (1..100).map { op(it, 500) }

        val parts = SyncEngine.chunks(ops, SyncOp.serializer())

        assertTrue(parts.size > 1)
        assertEquals(ops.map { it.rev }, parts.flatten().map { it.rev })
        assertTrue(parts.all { pushBodySize(it) <= SyncEngine.PUSH_BYTES })
    }

    @Test
    fun hugeOpGoesAlone() {
        val parts = SyncEngine.chunks(listOf(op(1, 100), op(2, 20_000), op(3, 100)), SyncOp.serializer())

        assertEquals(listOf(listOf(1L), listOf(2L), listOf(3L)), parts.map { part -> part.map { it.rev } })
    }

    @Test
    fun chunksOfNothingIsNothing() {
        assertEquals(emptyList(), SyncEngine.chunks(emptyList<SyncOp>(), SyncOp.serializer()))
    }

    // --- замок

    @Test
    fun parallelCallsKeepJournalAndFileConsistent() = runBlocking {
        val dir = tempDir()
        val adapter = MapAdapter()
        val engine = SyncEngine("dev", listOf(adapter), File(dir, "sync.json"), File(dir, "blobs"), retryPauseMs = 0)
        val workers = 8
        val perWorker = 50

        withContext(Dispatchers.Default) {
            (0 until workers).map { w ->
                async {
                    repeat(perWorker) { i ->
                        val rev = (w * perWorker + i + 1).toLong()
                        engine.apply(listOf(SyncChange("setting", "w$w-$i", jsonOf(i), rev)))
                        engine.pendingOps()
                        engine.scan()
                    }
                }
            }.awaitAll()
        }

        assertEquals(workers * perWorker, adapter.values.size)
        assertEquals(workers * perWorker, engine.journal.rows.size)
        assertFalse(File(dir, "sync.json.tmp").exists())
        val saved = assertNotNull(SyncJournal.decode(File(dir, "sync.json").readText()))
        assertEquals(workers * perWorker, saved.rows.size)
    }

    private fun op(i: Int, size: Int) =
        SyncOp("d:setting:k$i:$i", "setting", "k$i", JsonPrimitive("x".repeat(size)), clientTs = 1, rev = i.toLong())
}
