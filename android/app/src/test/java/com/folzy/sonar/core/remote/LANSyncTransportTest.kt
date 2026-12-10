package com.folzy.sonar.core.remote

import com.folzy.sonar.core.sync.SyncOp
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

// LAN-транспорт: вход ключом, push / pull страницами, ошибки ПК, обрывы, таймауты и — отдельно — отмена.

class LANSyncTransportTest {
    private val op = SyncOp("d:like:sc:1:1", "like", "sc:1", JsonPrimitive(1), clientTs = 1L, rev = 1)

    private fun connector(extra: (FakeConnection, Sent) -> Unit = syncPc()) = FakeConnector(script = pcScript(extra = extra))

    /** ПК с синком: push принимает всё, pull отдаёт две страницы. */
    private fun syncPc(): (FakeConnection, Sent) -> Unit = { c, m ->
        when (m.type) {
            "sync_push" -> c.say(pcReply("sync_push", m.id, """{"applied":["d:like:sc:1:1"]}"""))
            "sync_pull" -> {
                val since = (m.body["since"] as JsonPrimitive).content.toLong()
                if (since == 0L) {
                    c.say(pcReply("sync_pull", m.id, """{"rev":5,"more":true,"changes":[{"type":"like","key":"sc:1","value":1,"rev":5}]}"""))
                } else {
                    c.say(pcReply("sync_pull", m.id, """{"rev":8,"changes":[{"type":"like","key":"sc:2","value":1,"rev":8}]}"""))
                }
            }
        }
    }

    private fun transport(
        connector: FakeConnector,
        known: RemotePC? = testPC,
        browser: FakeBrowser = FakeBrowser(listOf(testPC)),
        onUnpaired: () -> Unit = {},
        findMs: Long = 200,
        replyMs: Long = 2_000,
        key: String = TEST_KEY,
    ) = LANSyncTransport(TEST_PC_ID, key, testPhone, known, connector, { browser }, onUnpaired, findMs, replyMs)

    @Test
    fun pushLogsInWithKeyThenSendsOps() = runBlocking {
        val connector = connector()
        val lan = transport(connector)

        val reply = lan.push(listOf(op))

        assertEquals(listOf("d:like:sc:1:1"), reply.applied)
        assertEquals(listOf("hello", "sync_push"), connector.last.types())
        val hello = connector.last.sent.first()
        assertEquals(TEST_KEY, (hello.body["key"] as JsonPrimitive).content)
        lan.close()
        assertTrue(connector.last.cancelled)
    }

    @Test
    fun pullFollowsMorePages() = runBlocking {
        val connector = connector()
        val lan = transport(connector)

        val all = lan.pull(0)

        assertEquals(8L, all.rev)
        assertEquals(listOf("sc:1", "sc:2"), all.changes.map { it.key })
        assertEquals(1, connector.connections.size, "обе страницы — по одной связи")
        assertEquals(listOf("hello", "sync_pull", "sync_pull"), connector.last.types())
    }

    @Test
    fun sideIsLanWithoutPlays() = runBlocking {
        val lan = transport(connector())

        assertEquals("lan:pc-1", lan.target)
        assertFalse(lan.sendsPlays)
        assertEquals(0, lan.plays(emptyList()))
        assertTrue(connector().connections.isEmpty())
    }

    @Test
    fun secondRequestReusesConnectionAndCloseOpensNew() = runBlocking {
        val connector = connector()
        val lan = transport(connector)

        lan.push(listOf(op))
        lan.push(listOf(op))
        assertEquals(1, connector.connections.size)
        lan.close()
        lan.push(listOf(op))

        assertEquals(2, connector.connections.size)
        lan.close()
    }

    @Test
    fun findsPcThroughBrowserWhenAddressUnknown() = runBlocking {
        val connector = connector()
        val browser = FakeBrowser(listOf(RemotePC("other", "Other", "10.0.0.9", 1), testPC))
        val lan = transport(connector, known = null, browser = browser)

        lan.push(listOf(op))

        assertEquals("192.168.1.5", connector.last.pc.host)
        assertEquals(1, browser.started)
        assertEquals(1, browser.stopped, "поиск закрывается после находки")
        lan.close()
    }

    @Test
    fun knownPcOfAnotherIdIsIgnored() = runBlocking {
        val browser = FakeBrowser(listOf(testPC))
        val lan = transport(connector(), known = RemotePC("elsewhere", "X", "1.1.1.1", 1), browser = browser)

        lan.push(listOf(op))

        assertEquals(1, browser.started)
        lan.close()
    }

    @Test
    fun pcNotInNetworkIsNotFoundAfterTimeout() = runBlocking {
        val browser = FakeBrowser(emptyList())
        val lan = transport(connector(), known = null, browser = browser, findMs = 50)

        assertFailsWith<RemoteSyncError.NotFound> { lan.push(listOf(op)) }

        assertEquals(1, browser.stopped)
    }

    @Test
    fun browserFailureIsNotFoundAtOnce() = runBlocking {
        val lan = transport(connector(), known = null, browser = FakeBrowser(failWith = "denied"), findMs = 5_000)

        assertFailsWith<RemoteSyncError.NotFound> { withTimeout(1_000) { lan.push(listOf(op)) } }
        Unit
    }

    @Test
    fun welcomeFromAnotherPcIsRefused() = runBlocking {
        val connector = FakeConnector { c, m -> if (m.type == "hello") c.say(welcomeText(m.id, pcId = "impostor")) }
        val lan = transport(connector)

        val error = assertFailsWith<RemoteSyncError.Refused> { lan.push(listOf(op)) }

        assertEquals("wrong_pc", error.code)
    }

    @Test
    fun wrongKeyIsNotPairedAndEndsSyncing() = runBlocking {
        var forgotten = 0
        val lan = transport(connector(), key = "w".repeat(43), onUnpaired = { forgotten++ })

        val error = assertFailsWith<RemoteSyncError.Refused> { lan.push(listOf(op)) }

        assertEquals("not_paired", error.code)
        assertTrue(lan.endsSyncing(error))
        assertEquals(1, forgotten)
        assertFalse(lan.endsSyncing(RemoteSyncError.Timeout))
        assertFalse(lan.endsSyncing(java.io.IOException("x")))
    }

    @Test
    fun errorForARequestFailsThatRequest() = runBlocking {
        val lan = transport(connector { c, m -> if (m.type == "sync_push") c.say(pcReply("error", m.id, """{"code":"too_big"}""")) })

        val error = assertFailsWith<RemoteSyncError.Refused> { lan.push(listOf(op)) }

        assertEquals("too_big", error.code)
        lan.close()
    }

    @Test
    fun errorForUnknownRequestDoesNotFailOthers() = runBlocking {
        // ответ-ошибка на давно снятый запрос (re неизвестен) приходит раньше настоящего ответа: ждущий запрос не трогаем
        val lan = transport(
            connector { c, m ->
                if (m.type == "sync_push") {
                    c.say(pcReply("error", "s999", """{"code":"too_big"}"""))
                    c.say(pcReply("sync_push", m.id, """{"applied":["d:like:sc:1:1"]}"""))
                }
            },
        )

        assertEquals(listOf("d:like:sc:1:1"), lan.push(listOf(op)).applied)
        lan.close()
    }

    @Test
    fun errorWithoutRequestIdFailsEveryWaitingRequest() = runBlocking {
        val lan = transport(connector { c, m -> if (m.type == "sync_push") c.say(pcReply("error", null, """{"code":"too_big"}""")) })

        assertEquals("too_big", assertFailsWith<RemoteSyncError.Refused> { lan.push(listOf(op)) }.code)
        lan.close()
    }

    @Test
    fun failedHelloCancelsTheConnection() = runBlocking {
        val connector = connector()
        val lan = transport(connector, key = "w".repeat(43))

        assertFailsWith<RemoteSyncError.Refused> { lan.push(listOf(op)) }

        assertTrue(connector.last.cancelled, "связь после неудачного входа не держим")
        lan.close()
    }

    @Test
    fun byeUnpairedMeansNotPairedOtherByeMeansClosed() = runBlocking {
        val unpaired = transport(connector { c, m -> if (m.type == "sync_push") c.say(pcReply("bye", null, """{"reason":"unpaired"}""")) })
        assertEquals("not_paired", assertFailsWith<RemoteSyncError.Refused> { unpaired.push(listOf(op)) }.code)

        val disabled = transport(connector { c, m -> if (m.type == "sync_push") c.say(pcReply("bye", null, """{"reason":"disabled"}""")) })
        assertFailsWith<RemoteSyncError.Closed> { disabled.push(listOf(op)) }
        Unit
    }

    @Test
    fun connectionDropMidRequestIsClosed() = runBlocking {
        val lan = transport(connector { c, m -> if (m.type == "sync_push") c.emit(RemoteEvent.Closed("reset")) })

        assertFailsWith<RemoteSyncError.Closed> { lan.push(listOf(op)) }
        Unit
    }

    @Test
    fun silentPcIsTimeout() = runBlocking {
        val lan = transport(connector { _, _ -> }, replyMs = 50)

        assertFailsWith<RemoteSyncError.Timeout> { lan.push(listOf(op)) }
        lan.close()
    }

    @Test
    fun wrongReplyTypeIsBadReply() = runBlocking {
        val lan = transport(connector { c, m -> if (m.type == "sync_push") c.say(pcReply("sync_pull", m.id, """{"rev":1,"changes":[]}""")) })

        assertFailsWith<RemoteSyncError.BadReply> { lan.push(listOf(op)) }
        lan.close()
    }

    @Test
    fun strayStateAndPongAreIgnored() = runBlocking {
        val lan = transport(
            connector { c, m ->
                if (m.type == "sync_push") {
                    c.say(pcReply("state", null, """{"playing":true}"""))
                    c.say(pcReply("pong", "zzz"))
                    c.say(pcReply("sync_push", m.id, """{"applied":[]}"""))
                }
            },
        )

        assertEquals(emptyList(), lan.push(listOf(op)).applied)
        lan.close()
    }

    @Test
    fun garbageFromPcIsSkipped() = runBlocking {
        val lan = transport(
            connector { c, m ->
                if (m.type == "sync_push") {
                    c.say("not json")
                    c.say("""{"v":9,"type":"sync_push"}""")
                    c.say(pcReply("sync_push", m.id, """{"applied":["ok"]}"""))
                }
            },
        )

        assertEquals(listOf("ok"), lan.push(listOf(op)).applied)
        lan.close()
    }

    @Test
    fun fileListAndChunkGoThroughTheSameConnection() = runBlocking {
        val connector = connector { c, m ->
            when (m.type) {
                "file_list" -> c.say(pcReply("file_list", m.id, """{"files":[],"next":null}"""))
                "file_get" -> c.say(pcReply("file_chunk", m.id, """{"ref":"sc:1","offset":0,"size":0,"mime":"audio/mpeg","data":"","done":true}"""))
            }
        }
        val lan = transport(connector)

        val page = lan.fileList(0)
        val chunk = lan.fileChunk("sc:1", 0)

        assertTrue(page.files.isEmpty())
        assertTrue(chunk.done)
        assertEquals(listOf("hello", "file_list", "file_get"), connector.last.types())
        lan.close()
    }

    // MARK: - Отмена

    @Test
    fun cancellingTheCallerStopsWaitingAndClosesTheConnection() = runBlocking {
        val connector = connector { _, _ -> } // ПК молчит на sync_pull
        val lan = transport(connector, replyMs = 60_000)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { lan.pull(0) }
        withTimeout(2_000) { while (connector.connections.isEmpty() || !connector.last.types().contains("hello")) yield() }
        withTimeout(2_000) { while (!connector.last.types().contains("sync_pull")) yield() }

        withTimeout(2_000) { job.cancelAndJoin() }

        assertTrue(job.isCancelled)
        assertTrue(connector.last.cancelled, "связь закрыта, а не висит до таймаута")
    }

    @Test
    fun cancellingWhileSearchingStopsTheBrowser() = runBlocking {
        val browser = FakeBrowser(emptyList())
        val lan = transport(connector(), known = null, browser = browser, findMs = 60_000)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { lan.push(listOf(op)) }
        withTimeout(2_000) { while (browser.started == 0) yield() }

        withTimeout(2_000) { job.cancelAndJoin() }

        assertEquals(1, browser.stopped)
    }

    @Test
    fun closeFailsTheWaitingRequestWithClosed() = runBlocking {
        val connector = connector { _, _ -> }
        val lan = transport(connector, replyMs = 60_000)
        val waiting = async { runCatching { lan.pull(0) }.exceptionOrNull() }
        withTimeout(2_000) { while (connector.connections.isEmpty() || !connector.last.types().contains("sync_pull")) yield() }

        lan.close()

        assertEquals(RemoteSyncError.Closed, withTimeout(2_000) { waiting.await() })
        assertTrue(connector.last.cancelled)
    }

    @Test
    fun cancelledRequestIsNotReportedAsAnError() = runBlocking {
        val connector = connector { _, _ -> }
        val lan = transport(connector, replyMs = 60_000)
        var failure: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                lan.pull(0)
            } catch (error: Throwable) {
                failure = error
                throw error
            }
        }
        withTimeout(2_000) { while (connector.connections.isEmpty() || !connector.last.types().contains("sync_pull")) yield() }

        job.cancelAndJoin()

        assertTrue(failure is CancellationException, "наружу — отмена, а не Closed/Timeout: $failure")
        assertNotEquals(RemoteSyncError.Closed, failure)
    }
}
