package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ApiError
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

// Порт `SyncBlobTests` (ios/SonarTests/SyncBlobTests.swift): заглушки `$blob`, докачка кусками, снимок страницами.

class SyncBlobEngineTest {
    private val avatarKey = SyncKey("setting", "profile.avatar")

    private fun engineOf(adapter: MapAdapter, dir: File = tempDir(), file: File? = null) =
        SyncEngine("ios", listOf(adapter), file = file, blobDir = dir, retryPauseMs = 0)

    private fun bodyValue(n: Int) = JsonPrimitive("a".repeat(n))

    // --- заглушка

    @Test
    fun stubGoesToPendingNotToStore() {
        val adapter = MapAdapter()
        val engine = engineOf(adapter)

        assertEquals(0, engine.apply(listOf(blobStub("abc", 20_000, rev = 5))))

        assertTrue(adapter.values.isEmpty(), "заглушка в хранилище не попадает")
        assertEquals(SyncJournal.BlobRef("abc", 20_000, 5), engine.journal.blobs[avatarKey])
        assertEquals(5L, engine.journal.pulledRev, "курсор идёт дальше")
        assertNull(engine.journal.value(avatarKey), "строка журнала не тронута")
    }

    @Test
    fun newVersionDropsOldPending() {
        val adapter = MapAdapter()
        val engine = engineOf(adapter)
        engine.apply(listOf(blobStub("abc", 20_000, rev = 5)))

        engine.apply(listOf(SyncChange("setting", "profile.avatar", JsonPrimitive("small"), rev = 6)))
        assertTrue(engine.journal.blobs.isEmpty())
        assertEquals(JsonPrimitive("small"), adapter.values["profile.avatar"])

        engine.apply(listOf(blobStub("def", 30_000, rev = 7)))
        engine.apply(listOf(blobStub("ghi", 31_000, rev = 8)))
        assertEquals("ghi", engine.journal.blobs[avatarKey]?.sha, "новая заглушка заменяет старую")
    }

    @Test
    fun pendingSurvivesRestart() {
        val file = File(tempDir(), "sync.json")
        engineOf(MapAdapter(), file = file).apply(listOf(blobStub("abc", 20_000, rev = 5)))

        val again = engineOf(MapAdapter(), file = file)

        assertEquals("abc", again.journal.blobs[avatarKey]?.sha)
    }

    @Test
    fun unsafeShaIsNotFetchedAndWaitIsDropped() = runBlocking {
        val transport = BlobTransport()
        val engine = engineOf(MapAdapter())
        engine.apply(listOf(blobStub("../etc/passwd", 100, rev = 3)))

        assertEquals(0, engine.fetchBlobs(transport))

        assertTrue(transport.ranges.isEmpty(), "странный sha в запрос не идёт")
        assertTrue(engine.journal.blobs.isEmpty())
    }

    // --- докачка

    @Test
    fun blobFetchedByTwoRangesAndApplied() = runBlocking {
        val (data, sha) = blobBody(20_000)
        val transport = BlobTransport(hashMapOf(sha to data))
        val adapter = MapAdapter()
        val engine = engineOf(adapter)
        // заглушка с поздней страницы «Получить всё»: курсор там стоит ниже её rev
        engine.apply(listOf(blobStub(sha, data.size, rev = 3)), moveCursor = false)

        val done = engine.fetchBlobs(transport)

        assertEquals(1, done)
        assertEquals(0L, engine.journal.pulledRev, "докачка курсор pull не двигает")
        assertEquals(listOf("bytes=0-12287", "bytes=12288-${data.size - 1}"), transport.ranges)
        assertEquals(bodyValue(20_000), adapter.values["profile.avatar"])
        assertTrue(engine.journal.blobs.isEmpty())
    }

    @Test
    fun smallBlobIsOneRequestWithoutRange() = runBlocking {
        val (data, sha) = blobBody(100)
        val transport = BlobTransport(hashMapOf(sha to data))
        val engine = engineOf(MapAdapter())
        engine.apply(listOf(blobStub(sha, data.size, rev = 3)))

        assertEquals(1, engine.fetchBlobs(transport))

        assertEquals(listOf("-"), transport.ranges)
    }

    @Test
    fun wrongHashKeepsPendingThenDropsAfterThree() = runBlocking {
        val (data, _) = blobBody(100)
        val transport = BlobTransport(hashMapOf("deadbeef" to data))
        val adapter = MapAdapter()
        val engine = engineOf(adapter)
        engine.apply(listOf(blobStub("deadbeef", data.size, rev = 3)))

        for (attempt in 1..2) {
            assertEquals(0, engine.fetchBlobs(transport))
            assertEquals(1, engine.journal.blobs.size, "попытка $attempt: битое тело не применяем, ждём")
        }
        engine.fetchBlobs(transport)

        assertTrue(engine.journal.blobs.isEmpty(), "третий несход — ожидание снято")
        assertTrue(adapter.values.isEmpty())
    }

    /** Обрыв посередине: накопленное лежит в `.part`, следующий раз качает с места обрыва; каждый кусок — до 3 попыток. */
    @Test
    fun resumesFromPartFileAfterBreak() = runBlocking {
        val (data, sha) = blobBody(30_000)
        val transport = BlobTransport(hashMapOf(sha to data))
        val adapter = MapAdapter()
        val dir = tempDir()
        val engine = engineOf(adapter, dir)
        engine.apply(listOf(blobStub(sha, data.size, rev = 3)))

        transport.fail = { _, range -> if (range != null && range.first > 0) throw IOException("обрыв") }
        assertEquals(0, engine.fetchBlobs(transport))
        assertEquals(
            listOf("bytes=0-12287", "bytes=12288-24575", "bytes=12288-24575", "bytes=12288-24575"),
            transport.ranges,
            "второй кусок — три попытки",
        )
        assertEquals(12_288, File(dir, "$sha.part").length())

        transport.fail = { _, _ -> }
        assertEquals(1, engine.fetchBlobs(transport))
        assertEquals(
            listOf("bytes=12288-24575", "bytes=24576-${data.size - 1}"),
            transport.ranges.drop(4),
            "первый кусок заново не качали",
        )
        assertEquals(bodyValue(30_000), adapter.values["profile.avatar"])
        assertFalse(File(dir, "$sha.part").exists(), ".part убран")
    }

    @Test
    fun failedBlobDoesNotStopTheNext() = runBlocking {
        val (data, sha) = blobBody(100)
        val transport = BlobTransport(hashMapOf(sha to data))
        transport.fail = { name, _ -> if (name == "bad") throw IOException("таймаут") }
        val adapter = MapAdapter()
        val engine = engineOf(adapter)
        engine.apply(
            listOf(
                blobStub("bad", 100, rev = 3), // profile.avatar — первая по порядку, падает
                blobStub(sha, data.size, rev = 4, key = "profile.banner"),
            ),
        )

        val done = engine.fetchBlobs(transport)

        assertEquals(1, done)
        assertEquals(bodyValue(100), adapter.values["profile.banner"])
        assertEquals(listOf("profile.avatar"), engine.journal.blobs.keys.map { it.key }, "упавшая осталась")
    }

    @Test
    fun networkErrorKeepsAnd404Removes() = runBlocking {
        val engine = engineOf(MapAdapter())
        engine.apply(listOf(blobStub("abc", 100, rev = 3)))

        val down = BlobTransport().apply { fail = { _, _ -> throw IOException("таймаут") } }
        assertEquals(0, engine.fetchBlobs(down))
        assertEquals(1, engine.journal.blobs.size, "ошибка сети — остаётся")

        val gone = BlobTransport() // тела нет — 404
        assertEquals(0, engine.fetchBlobs(gone))
        assertTrue(engine.journal.blobs.isEmpty(), "404 — на сервере её уже нет")
        assertEquals(1, gone.ranges.size, "404 повторять незачем")
    }

    @Test
    fun syncOnceStartsBlobFetchInBackground() = runBlocking {
        val (data, sha) = blobBody(100)
        val transport = BlobTransport(hashMapOf(sha to data))
        transport.pulled = listOf(blobStub(sha, data.size, rev = 3))
        val adapter = MapAdapter()
        val engine = engineOf(adapter)

        engine.syncOnce(transport)
        engine.awaitBlobFetch()

        assertEquals(bodyValue(100), adapter.values["profile.avatar"])
        assertTrue(engine.journal.blobs.isEmpty())
    }

    // --- снимок страницами

    private fun page(rev: Long, next: Long, more: Boolean, vararg changes: Pair<String, Long>) =
        SnapshotPage(rev, changes.map { SyncChange("setting", it.first, JsonPrimitive(it.second.toInt()), it.second) }, next, more)

    @Test
    fun takeAllCollectsTwoSnapshotPages() = runBlocking {
        val transport = PagedSnapshotTransport { after ->
            when (after) {
                0L -> page(5, 2, true, "a" to 1L, "b" to 2L)
                2L -> page(9, 9, false, "c" to 9L)
                else -> throw ApiError(404, "not_found", "нет")
            }
        }
        val adapter = MapAdapter().apply { values["stale"] = jsonOf(0) } // на сервере нет — «Получить» её уберёт
        val file = File(tempDir(), "sync.json")
        val engine = engineOf(adapter, file = file)

        val applied = engine.takeAll(transport)

        assertEquals(listOf(0L, 2L), transport.afters)
        assertEquals(mapOf<String, kotlinx.serialization.json.JsonElement>("a" to JsonPrimitive(1), "b" to JsonPrimitive(2), "c" to JsonPrimitive(9)), adapter.values)
        assertEquals(4, applied, "три пришедших и одно удалённое")
        assertEquals(5L, engine.journal.pulledRev, "курсор — rev первой страницы: удаление между страницами придёт следующим pull")
        assertEquals(0, engine.pendingCount)
        val restarted = engineOf(adapter, file = file)
        assertEquals(5L, restarted.journal.pulledRev)
        assertEquals(engine.journal.rev, restarted.journal.pushedRev)
    }

    @Test
    fun changingTargetDuringSnapshotIgnoresLatePageAndDropsTemporaryCursor() = runBlocking {
        val file = File(tempDir(), "sync.json")
        val adapter = MapAdapter().apply { values["mine"] = jsonOf(7) }
        val engine = engineOf(adapter, file = file)
        engine.scan()
        engine.markPushed(engine.journal.rev)
        val transport = PagedSnapshotTransport { after ->
            if (after == 0L) page(5, 1, true, "a" to 1L) else {
                engine.use("lan:test")
                page(9, 9, false, "late" to 9L)
            }
        }
        assertEquals(0, engine.takeAll(transport))
        val restarted = engineOf(adapter, file = file)
        assertEquals("lan:test", restarted.journal.target)
        assertEquals(0L to 0L, restarted.journal.pushedRev to restarted.journal.pulledRev)
        assertEquals(setOf("mine", "a"), adapter.values.keys)
        assertEquals(2, restarted.pendingCount)
    }

    @Test
    fun restartDuringSnapshotKeepsPendingAndPullsDeletionBetweenPages() = runBlocking {
        val dir = tempDir()
        val file = File(dir, "sync.json")
        val interrupted = File(dir, "interrupted.json")
        val adapter = MapAdapter().apply { values["mine"] = jsonOf(7) }
        val engine = engineOf(adapter, file = file)
        engine.scan()
        val transport = PagedSnapshotTransport { after ->
            when (after) {
                0L -> page(5, 1, true, "a" to 1L)
                1L -> page(9, 9, true, "b" to 9L)
                else -> {
                    // Копия до обработки ошибки: если процесс убит, catch уже не перепишет этот журнал.
                    file.copyTo(interrupted)
                    throw IOException("обрыв")
                }
            }
        }
        assertFailsWith<IOException> { engine.takeAll(transport) }
        val restarted = engineOf(adapter, file = interrupted)
        assertEquals(0L to 0L, restarted.journal.pushedRev to restarted.journal.pulledRev)
        assertEquals(listOf("mine"), restarted.pendingOps().ops.map { it.key })
        assertEquals(JsonPrimitive(1), adapter.values["a"])
        val reply = restarted.syncOnce(object : StubTransport() {
            override suspend fun pull(since: Long): SyncPullReply {
                val deletion = SyncChange("setting", "a", JsonNull, rev = 6)
                return SyncPullReply(9, listOf(deletion).filter { it.rev > since })
            }
        })
        assertEquals(1, reply.pushed)
        assertNull(adapter.values["a"])
        assertEquals(JsonPrimitive(9), adapter.values["b"])
    }

    @Test
    fun takeAllErrorOnLaterPageRestoresPushedCursor() = runBlocking {
        val transport = PagedSnapshotTransport { after ->
            if (after == 0L) page(5, 1, true, "a" to 1L) else throw IOException("таймаут")
        }
        val adapter = MapAdapter().apply { values["mine"] = jsonOf(7) }
        val engine = engineOf(adapter)
        engine.scan()
        assertEquals(1, engine.pendingOps().ops.size)

        assertFailsWith<IOException> { engine.takeAll(transport) }

        assertEquals(listOf("mine"), engine.pendingOps().ops.map { it.key }, "своё неотправленное не забыто")
        assertEquals(0L, engine.journal.pulledRev, "курсор pull как был")
    }

    @Test
    fun takeAllFirstPageFailureLosesNothing() = runBlocking {
        val adapter = MapAdapter().apply { values["mine"] = jsonOf(7) }
        val engine = engineOf(adapter)
        engine.scan()

        assertFailsWith<IOException> { engine.takeAll(PagedSnapshotTransport { throw IOException("нет сети") }) }

        assertEquals(1, engine.pendingCount)
        assertEquals(jsonOf(7), adapter.values["mine"])
    }

    @Test
    fun stuckPagingThrows() = runBlocking {
        val transport = PagedSnapshotTransport { page(5, 0, true) }
        val engine = engineOf(MapAdapter())

        assertFailsWith<SyncError.BadPaging> { engine.takeAll(transport) }
        Unit
    }

    @Test
    fun snapshotOperationsNeedTransportThatCanDoThem() = runBlocking {
        val bare = object : SyncTransport {
            override suspend fun push(ops: List<SyncOp>) = SyncPushReply(ops.map { it.opId })
            override suspend fun pull(since: Long) = SyncPullReply(0, emptyList())
            override suspend fun plays(plays: List<PlayUpload>) = plays.size
        }
        val engine = engineOf(MapAdapter())

        assertFailsWith<SyncError.SnapshotUnsupported> { engine.takeAll(bare) }
        assertFailsWith<SyncError.SnapshotUnsupported> { engine.sendAll(bare) }
        assertFailsWith<SyncError.SnapshotUnsupported> { bare.blobPart("abc", null) }
        Unit
    }
}
