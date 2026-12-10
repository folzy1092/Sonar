package com.folzy.sonar.core.remote

import com.folzy.sonar.core.model.Track
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Test

// Перенос скачанного с ПК: куски, докачка, сверка размера, удаление битого, защита имени файла, офлайн, отмена.

class PCFileTransferTest {
    private class Sink(val downloaded: MutableSet<String> = mutableSetOf(), val queued: MutableSet<String> = mutableSetOf()) : PCFileSink {
        val adopted = LinkedHashMap<String, ByteArray>()
        val qualities = mutableListOf<String>()

        override fun isDownloaded(ref: String) = ref in downloaded

        override fun isQueued(ref: String) = ref in queued

        override suspend fun adopt(track: Track, part: File, mime: String, quality: String) {
            adopted[track.ref] = part.readBytes()
            qualities += quality
            part.delete()
        }
    }

    /** ПК с файлами в памяти; [chunk] — размер куска; [tamper] подменяет ответ. */
    private class Source(
        val files: List<PCFile>,
        val bytes: Map<String, ByteArray>,
        private val chunk: Int = 4,
        private val pages: Int = 1,
    ) : PCFileSource {
        val asked = mutableListOf<Pair<String, Long>>()
        var closed = false
        var tamper: (PCFileChunk) -> PCFileChunk = { it }
        var failAt: (String, Long) -> Throwable? = { _, _ -> null }

        override suspend fun fileList(from: Int): PCFilePage {
            val per = (files.size + pages - 1) / pages
            val slice = files.drop(from).take(maxOf(per, 1))
            val next = from + slice.size
            return PCFilePage(slice, next.takeIf { it < files.size })
        }

        override suspend fun fileChunk(ref: String, offset: Long): PCFileChunk {
            asked += ref to offset
            failAt(ref, offset)?.let { throw it }
            val all = bytes[ref] ?: throw RemoteSyncError.Refused("not_found")
            val end = minOf(all.size.toLong(), offset + chunk).toInt()
            val data = all.copyOfRange(offset.toInt(), end)
            val file = files.first { it.ref == ref }
            return tamper(PCFileChunk(ref, offset, all.size.toLong(), file.mime, data, done = end >= all.size, stamp = file.stamp))
        }

        override fun close() {
            closed = true
        }
    }

    private val parts = Files.createTempDirectory("sonar-pc-parts").toFile().also { it.deleteOnExit() }

    private fun file(ref: String, size: Int, stamp: Long? = null, trackRef: String = ref) =
        PCFile(ref, size.toLong(), "audio/mpeg", track(trackRef), stamp)

    private fun content(size: Int, seed: Int = 1) = ByteArray(size) { ((it * 7 + seed) % 251).toByte() }

    private fun transfer(sink: Sink, offline: Boolean = false) = PCFileTransfer(sink, parts, { offline }, Dispatchers.Unconfined)

    private fun partFiles() = parts.listFiles().orEmpty().map { it.name }.sorted()

    @Test
    fun takesEveryMissingFileInChunks() = runBlocking {
        val a = content(10, 1)
        val b = content(3, 2)
        val source = Source(listOf(file("sc:1", 10), file("sc:2", 3)), mapOf("sc:1" to a, "sc:2" to b), chunk = 4, pages = 2)
        val sink = Sink()
        val transfer = transfer(sink)

        transfer.run(source)

        assertContentEquals(a, sink.adopted["sc:1"])
        assertContentEquals(b, sink.adopted["sc:2"])
        val state = transfer.state.value
        assertEquals(2, state.done)
        assertEquals(2, state.total)
        assertEquals(2, state.lastCount)
        assertNull(state.lastError)
        assertFalse(state.running)
        assertTrue(source.closed)
        assertEquals(listOf(0L, 4L, 8L), source.asked.filter { it.first == "sc:1" }.map { it.second })
        assertEquals(emptyList(), partFiles(), "ни .part, ни .print не осталось")
        assertEquals("С ПК", sink.qualities.first())
    }

    @Test
    fun skipsWhatIsAlreadyThereQueuedDuplicatedHugeOrForeign() = runBlocking {
        val files = listOf(
            file("sc:1", 4), file("sc:2", 4), file("sc:3", 4), file("sc:3", 4),
            PCFile("sc:big", PCFileTransfer.MAX_FILE_BYTES + 1, "audio/mpeg", track("sc:big")),
            file("sc:alien", 4, trackRef = "sc:other"),
            file("sc:ok", 4),
        )
        val bytes = files.associate { it.ref to content(4) }
        val sink = Sink(downloaded = mutableSetOf("sc:1"), queued = mutableSetOf("sc:2"))

        transfer(sink).run(Source(files, bytes))

        assertEquals(listOf("sc:3", "sc:ok"), sink.adopted.keys.toList())
    }

    @Test
    fun resumesFromPartOfTheSameVersion() = runBlocking {
        val data = content(10)
        val part = File(parts, "sc_1.part")
        part.writeBytes(data.copyOf(4))
        PCFileTransfer.printFile(part).writeText(PCFileTransfer.fingerprint(10, 5))
        val source = Source(listOf(file("sc:1", 10, stamp = 5)), mapOf("sc:1" to data))
        val sink = Sink()

        transfer(sink).run(source)

        assertEquals(4L, source.asked.first().second, "докачка с размера .part")
        assertContentEquals(data, sink.adopted["sc:1"])
    }

    @Test
    fun partOfAnotherVersionStartsOver() = runBlocking {
        val data = content(10, 3)
        val part = File(parts, "sc_1.part")
        part.writeBytes(ByteArray(4) { 99 })
        PCFileTransfer.printFile(part).writeText(PCFileTransfer.fingerprint(10, 1)) // другое время изменения
        val source = Source(listOf(file("sc:1", 10, stamp = 2)), mapOf("sc:1" to data))
        val sink = Sink()

        transfer(sink).run(source)

        assertEquals(0L, source.asked.first().second)
        assertContentEquals(data, sink.adopted["sc:1"])
    }

    @Test
    fun partWithoutPrintAndOversizedPartStartOver() = runBlocking {
        File(parts, "sc_1.part").writeBytes(content(4))
        File(parts, "sc_2.part").writeBytes(content(50))
        PCFileTransfer.printFile(File(parts, "sc_2.part")).writeText(PCFileTransfer.fingerprint(8, null))
        val source = Source(listOf(file("sc:1", 8), file("sc:2", 8)), mapOf("sc:1" to content(8, 1), "sc:2" to content(8, 2)))

        transfer(Sink()).run(source)

        assertEquals(listOf(0L, 4L), source.asked.filter { it.first == "sc:1" }.map { it.second })
        assertEquals(0L, source.asked.first { it.first == "sc:2" }.second)
    }

    @Test
    fun fileChangedOnPcMidwayRestartsOnce() = runBlocking {
        val old = content(8, 1)
        val fresh = content(6, 9)
        val source = Source(listOf(file("sc:1", 8, stamp = 1)), mapOf("sc:1" to old))
        val sink = Sink()
        var swapped = false
        source.tamper = { c ->
            if (c.offset == 4L && !swapped) {
                swapped = true
                // ПК успел перезаписать файл: другой размер и время изменения
                PCFileChunk("sc:1", 4, 6, c.mime, fresh.copyOfRange(4, 6), done = true, stamp = 2)
            } else if (swapped) {
                PCFileChunk(c.ref, c.offset, 6, c.mime, fresh.copyOfRange(c.offset.toInt(), minOf(6, c.offset.toInt() + 4)), done = c.offset + 4 >= 6, stamp = 2)
            } else {
                c
            }
        }

        transfer(sink).run(source)

        assertContentEquals(fresh, sink.adopted["sc:1"])
    }

    @Test
    fun sizeThatChangesTwiceIsBadReplyAndPartIsDeleted() = runBlocking {
        val source = Source(listOf(file("sc:1", 8)), mapOf("sc:1" to content(8)))
        var n = 0
        source.tamper = { c -> PCFileChunk(c.ref, c.offset, 8L + (++n) * 100, c.mime, c.data, c.done, null) }
        val sink = Sink()
        val transfer = transfer(sink)

        transfer.run(source)

        assertTrue(sink.adopted.isEmpty())
        assertEquals(RemoteSyncError.BadReply.message, transfer.state.value.lastError)
        assertEquals(emptyList(), partFiles(), "битое стёрто: докачивать нельзя")
    }

    @Test
    fun chunkBeyondPromisedSizeIsRefusedAndDeleted() = runBlocking {
        val source = Source(listOf(file("sc:1", 6)), mapOf("sc:1" to content(6)), chunk = 4)
        source.tamper = { c -> PCFileChunk(c.ref, c.offset, c.size, c.mime, ByteArray(100), done = false, stamp = c.stamp) }
        val sink = Sink()
        val transfer = transfer(sink)

        transfer.run(source)

        assertTrue(sink.adopted.isEmpty())
        assertNotNull(transfer.state.value.lastError)
        assertEquals(emptyList(), partFiles())
    }

    @Test
    fun wrongOffsetOrRefInChunkIsRefused() = runBlocking {
        val source = Source(listOf(file("sc:1", 8)), mapOf("sc:1" to content(8)))
        source.tamper = { c -> PCFileChunk(c.ref, c.offset + 1, c.size, c.mime, c.data, c.done, c.stamp) }
        val transfer = transfer(Sink())

        transfer.run(source)

        assertEquals(RemoteSyncError.BadReply.message, transfer.state.value.lastError)
        assertEquals(emptyList(), partFiles())
    }

    @Test
    fun shortFileThatClaimsDoneIsRefused() = runBlocking {
        val source = Source(listOf(file("sc:1", 8)), mapOf("sc:1" to content(8)), chunk = 4)
        source.tamper = { c -> PCFileChunk(c.ref, c.offset, c.size, c.mime, c.data, done = true, stamp = c.stamp) }
        val sink = Sink()

        transfer(sink).run(source)

        assertTrue(sink.adopted.isEmpty(), "4 байта из 8 — не файл")
    }

    @Test
    fun pathTraversalRefNeverLeavesPartsFolder() = runBlocking {
        val evil = "../../evil/../x"
        val data = content(5)
        val source = Source(listOf(file(evil, 5)), mapOf(evil to data))
        val sink = Sink()
        var seen: File? = null
        val spy = object : PCFileSink by sink {
            override suspend fun adopt(track: Track, part: File, mime: String, quality: String) {
                seen = part
                sink.adopt(track, part, mime, quality)
            }
        }

        PCFileTransfer(spy, parts, { false }, Dispatchers.Unconfined).run(source)

        val part = assertNotNull(seen)
        assertEquals(parts.canonicalFile, part.canonicalFile.parentFile)
        assertFalse(part.name.contains('/') || part.name.contains(".."))
        assertContentEquals(data, sink.adopted[evil])
        assertFalse(File(parts.parentFile, "evil").exists())
    }

    @Test
    fun fileGoneFromPcIsNotAnError() = runBlocking {
        val files = listOf(file("sc:1", 4), file("sc:2", 4))
        val source = Source(files, mapOf("sc:2" to content(4))) // sc:1 успели удалить
        val sink = Sink()
        val transfer = transfer(sink)

        transfer.run(source)

        assertEquals(listOf("sc:2"), sink.adopted.keys.toList())
        assertNull(transfer.state.value.lastError)
        assertEquals(1, transfer.state.value.total)
        assertEquals(1, transfer.state.value.lastCount)
    }

    @Test
    fun networkFailureKeepsPartForResume() = runBlocking {
        val data = content(10)
        val source = Source(listOf(file("sc:1", 10)), mapOf("sc:1" to data))
        source.failAt = { _, offset -> if (offset >= 8) IOException("обрыв") else null }
        val transfer = transfer(Sink())

        transfer.run(source)

        assertEquals("обрыв", transfer.state.value.lastError)
        assertEquals(8L, File(parts, "sc_1.part").length(), "оборванное сетью остаётся для докачки")
        assertTrue(source.closed)
    }

    @Test
    fun offlineModeStopsBeforeAnyTraffic() = runBlocking {
        val source = Source(listOf(file("sc:1", 4)), mapOf("sc:1" to content(4)))
        val transfer = transfer(Sink(), offline = true)

        transfer.run(source)

        assertTrue(source.asked.isEmpty())
        assertEquals("На ПК включён офлайн-режим", transfer.state.value.lastError)
        assertTrue(source.closed)
    }

    @Test
    fun offlineTurnedOnMidwayStopsBeforeNextFile() = runBlocking {
        val files = listOf(file("sc:1", 4), file("sc:2", 4))
        val source = Source(files, files.associate { it.ref to content(4) })
        val sink = Sink()
        var offline = false
        val transfer = PCFileTransfer(sink, parts, { offline }, Dispatchers.Unconfined)
        source.tamper = { c -> c.also { offline = true } }

        transfer.run(source)

        assertEquals(listOf("sc:1"), sink.adopted.keys.toList())
        assertEquals("На ПК включён офлайн-режим", transfer.state.value.lastError)
    }

    @Test
    fun cancellationPassesOutKeepsPartAndClosesSource() = runBlocking {
        val source = Source(listOf(file("sc:1", 10)), mapOf("sc:1" to content(10)))
        val transfer = transfer(Sink())
        source.failAt = { _, offset -> if (offset >= 4) kotlin.run { throw kotlinx.coroutines.CancellationException("стоп") } else null }

        val job = launch(start = CoroutineStart.UNDISPATCHED) { transfer.run(source) }
        withTimeout(2_000) { job.join() }

        assertTrue(job.isCancelled)
        assertFalse(transfer.state.value.running)
        assertTrue(source.closed)
        assertEquals(4L, File(parts, "sc_1.part").length())
    }

    @Test
    fun cancellingTheCallerMidTransferStopsIt() = runBlocking {
        val source = Source(listOf(file("sc:1", 10)), mapOf("sc:1" to content(10)))
        val transfer = transfer(Sink())
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        source.failAt = { _, offset -> if (offset >= 4) null.also { runBlocking { gate.await() } } else null }
        val job = launch(Dispatchers.Default) { transfer.run(source) }
        withTimeout(2_000) { while (source.asked.size < 2) yield() }

        job.cancel()
        gate.complete(Unit)
        withTimeout(2_000) { job.join() }

        assertFalse(transfer.state.value.running)
        assertTrue(source.closed)
    }

    @Test
    fun secondRunWhileRunningDoesNothing() = runBlocking {
        val source = Source(listOf(file("sc:1", 10)), mapOf("sc:1" to content(10)))
        val other = Source(listOf(file("sc:9", 4)), mapOf("sc:9" to content(4)))
        val sink = Sink()
        val transfer = transfer(sink)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        source.failAt = { _, offset -> if (offset >= 4) null.also { runBlocking { gate.await() } } else null }
        val job = launch(Dispatchers.Default) { transfer.run(source) }
        withTimeout(2_000) { while (source.asked.size < 2) yield() }

        transfer.run(other)
        gate.complete(Unit)
        job.join()

        assertTrue(other.asked.isEmpty())
        assertTrue(other.closed)
        assertEquals(listOf("sc:1"), sink.adopted.keys.toList())
    }

    @Test
    fun twoClaimsInARowGiveOneTransfer() = runBlocking {
        val source = Source(listOf(file("sc:1", 4)), mapOf("sc:1" to content(4)))
        val sink = Sink()
        val transfer = transfer(sink)

        assertTrue(transfer.claim(), "первое нажатие занимает передачу")
        assertTrue(transfer.state.value.running, "running — сразу, до запуска корутины")
        assertFalse(transfer.claim(), "второе нажатие подряд — ничего")

        transfer.runClaimed(source)

        assertEquals(listOf("sc:1"), sink.adopted.keys.toList())
        assertFalse(transfer.state.value.running)
        assertTrue(transfer.claim(), "после конца передачу можно занять снова")
        transfer.release()
        assertFalse(transfer.state.value.running)
    }

    @Test
    fun runWhileClaimedClosesItsSourceAndDoesNothing() = runBlocking {
        val other = Source(listOf(file("sc:9", 4)), mapOf("sc:9" to content(4)))
        val transfer = transfer(Sink())
        assertTrue(transfer.claim())

        transfer.run(other)

        assertTrue(other.asked.isEmpty())
        assertTrue(other.closed)
        transfer.release()
    }
}
