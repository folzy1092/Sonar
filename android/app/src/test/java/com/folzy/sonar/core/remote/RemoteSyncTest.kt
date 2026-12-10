package com.folzy.sonar.core.remote

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.sync.SyncChange
import com.folzy.sonar.core.sync.SyncOp
import com.folzy.sonar.core.sync.SyncPullReply
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

// Сообщения синка по Wi‑Fi: сборка, разбор, страницы, выбор стороны.

class RemoteSyncTest {
    private fun body(text: String) = (SonarJson.parseToJsonElement(text) as JsonObject)["body"] as JsonObject

    @Test
    fun pushEnvelopeHasOpsWithoutLocalRev() {
        val op = SyncOp("d:like:sc:1:3", "like", "sc:1", JsonPrimitive(1), clientTs = 1_800_000_000_000L, rev = 3)

        val text = RemoteSync.push(listOf(op), "s1")

        val sent = (body(text)["ops"] as JsonArray).single() as JsonObject
        assertEquals("d:like:sc:1:3", (sent["op_id"] as JsonPrimitive).content)
        assertEquals("like", (sent["type"] as JsonPrimitive).content)
        assertEquals(1_800_000_000_000L, (sent["client_ts"] as JsonPrimitive).content.toLong())
        assertFalse(sent.containsKey("rev"), "локальный rev на ПК не едет")
        assertTrue(text.startsWith("""{"body":{"ops":["""), text)
        assertTrue(text.endsWith(""""id":"s1","type":"sync_push","v":1}"""), text)
    }

    @Test
    fun pullAndFileMessagesAreStable() {
        assertEquals("""{"body":{"since":42},"id":"s1","type":"sync_pull","v":1}""", RemoteSync.pull(42, "s1"))
        assertEquals("""{"body":{"from":0},"id":"s2","type":"file_list","v":1}""", RemoteSync.fileList(0, "s2"))
        assertEquals("""{"body":{"offset":262144,"ref":"sc:1"},"id":"s3","type":"file_get","v":1}""", RemoteSync.fileGet("sc:1", 262144, "s3"))
    }

    @Test
    fun decodePushAndPull() {
        val pushed = RemoteSync.decode(pcReply("sync_push", "s1", """{"applied":["a","b"]}"""))
        assertEquals("s1", pushed.re)
        assertEquals(listOf("a", "b"), assertIs<RemoteSync.Reply.Pushed>(pushed.reply).reply.applied)

        val pulled = RemoteSync.decode(
            pcReply("sync_pull", "s2", """{"rev":9,"more":true,"changes":[{"type":"like","key":"sc:1","value":1,"rev":9},{"type":"like","key":"sc:2","value":null,"rev":8}]}"""),
        ).reply
        val page = assertIs<RemoteSync.Reply.Pulled>(pulled)
        assertEquals(9L, page.reply.rev)
        assertTrue(page.more)
        assertEquals(listOf("sc:1", "sc:2"), page.reply.changes.map { it.key })
    }

    @Test
    fun pullWithoutMoreMeansDone() {
        val page = assertIs<RemoteSync.Reply.Pulled>(RemoteSync.decode(pcReply("sync_pull", "s", """{"rev":3,"changes":[]}""")).reply)

        assertFalse(page.more)
    }

    @Test
    fun decodeFileListAndChunk() {
        val list = assertIs<RemoteSync.Reply.FileList>(
            RemoteSync.decode(
                pcReply(
                    "file_list", "s1",
                    """{"files":[{"ref":"sc:1","size":10,"mime":"audio/mpeg","stamp":5,"track":{"ref":"sc:1","title":"T","artist":"A","artists":[],"duration_ms":1,"explicit":false,"available":true}}],"next":50}""",
                ),
            ).reply,
        )
        assertEquals(50, list.next)
        assertEquals(10L, list.files.single().size)
        assertEquals(5L, list.files.single().stamp)

        val data = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        val chunk = assertIs<RemoteSync.Reply.FileChunk>(
            RemoteSync.decode(pcReply("file_chunk", "s2", """{"ref":"sc:1","offset":0,"size":3,"mime":"audio/mpeg","data":"$data","done":true}""")).reply,
        ).chunk
        assertContentEquals(byteArrayOf(1, 2, 3), chunk.data)
        assertTrue(chunk.done)
        assertNull(chunk.stamp)
    }

    @Test
    fun badChunkBodyIsRefused() {
        val bad = pcReply("file_chunk", "s", """{"ref":"sc:1","offset":0,"size":3,"mime":"m","data":"!!!not base64!!!","done":true}""")

        assertEquals("file_chunk", assertFailsWith<RemoteDecodeError.BadBody> { RemoteSync.decode(bad) }.what)
        assertFailsWith<RemoteDecodeError.BadBody> { RemoteSync.decode(pcReply("sync_pull", "s", """{"changes":[]}""")) }
    }

    @Test
    fun decodeErrorOtherAndBadInput() {
        assertEquals(RemoteSync.Reply.Error("too_big"), RemoteSync.decode(pcReply("error", "s1", """{"code":"too_big"}""")).reply)
        assertEquals(RemoteSync.Reply.Error("unknown"), RemoteSync.decode("""{"v":1,"type":"error"}""").reply)
        assertEquals(RemoteSync.Reply.Other("welcome"), RemoteSync.decode(pcReply("welcome", "i1")).reply)
        assertEquals(RemoteDecodeError.BadJson, assertFailsWith<RemoteDecodeError> { RemoteSync.decode("nope") })
        assertEquals(RemoteDecodeError.BadVersion(3), assertFailsWith<RemoteDecodeError> { RemoteSync.decode("""{"v":3,"type":"sync_pull"}""") })
    }

    // MARK: - Страницы

    private fun page(rev: Long, vararg keys: String) =
        SyncPullReply(rev, keys.map { SyncChange("like", it, JsonPrimitive(1), rev) })

    @Test
    fun pullAllFollowsMoreAndMergesChanges() = runBlocking {
        val asked = mutableListOf<Long>()
        val pages = listOf(page(5, "a") to true, page(9, "b") to true, page(12, "c") to false)

        val all = RemoteSync.pullAll(0) { since -> pages[asked.size].also { asked += since } }

        assertEquals(listOf(0L, 5L, 9L), asked)
        assertEquals(12L, all.rev)
        assertEquals(listOf("a", "b", "c"), all.changes.map { it.key })
    }

    @Test
    fun pullAllStopsWhenRevDoesNotMove() = runBlocking {
        var calls = 0

        val all = RemoteSync.pullAll(7) { calls++; page(7, "x") to true }

        assertEquals(1, calls, "ПК, который не двигает rev, не держит в цикле")
        assertEquals(7L, all.rev)
    }

    @Test
    fun pullAllIsBoundedByMaxPages() = runBlocking {
        var rev = 0L
        var calls = 0

        RemoteSync.pullAll(0) { calls++; page(++rev) to true }

        assertEquals(RemoteSync.MAX_PAGES, calls)
    }

    // MARK: - С кем синкаться

    private val pc = RemoteSyncPC("pc-1", "PC")

    @Test
    fun serverBeatsPcAndOfflineBeatsAll() {
        assertEquals(SyncTarget.Server, SyncTarget.choose(serverReady = true, offline = false, pc = pc, hasKey = { true }))
        assertEquals(SyncTarget.None, SyncTarget.choose(serverReady = true, offline = true, pc = pc, hasKey = { true }))
        assertEquals(SyncTarget.None, SyncTarget.choose(serverReady = false, offline = true, pc = pc, hasKey = { true }))
    }

    @Test
    fun pcNeedsAKeyAndIsChosenWithoutServer() {
        assertEquals(SyncTarget.Lan("pc-1"), SyncTarget.choose(false, false, pc) { true })
        assertEquals(SyncTarget.None, SyncTarget.choose(false, false, pc) { false })
        assertEquals(SyncTarget.None, SyncTarget.choose(false, false, null) { true })
    }

    @Test
    fun tagsDifferPerSide() {
        assertEquals("server", SyncTarget.Server.tag)
        assertEquals("lan:pc-1", SyncTarget.Lan("pc-1").tag)
        assertNull(SyncTarget.None.tag)
    }

    @Test
    fun errorTextsAreRussianAndDistinct() {
        assertEquals("ПК не найден в этой сети", RemoteSyncError.NotFound.message)
        assertEquals("На ПК включён офлайн-режим", RemoteSyncError.Refused("offline").message)
        assertEquals("Файла больше нет на ПК", RemoteSyncError.Refused("not_found").message)
        assertEquals("ПК не принял синхронизацию", RemoteSyncError.Refused("???").message)
        assertEquals(RemoteSyncError.Refused("x"), RemoteSyncError.Refused("x"))
    }
}
