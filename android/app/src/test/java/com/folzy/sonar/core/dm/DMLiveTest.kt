package com.folzy.sonar.core.dm

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.storage.InMemorySecretStore
import com.folzy.sonar.core.account.SessionVault
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Цикл ЛС: сокет и опрос, офлайн, фон, выход, пауза после обрыва, запросы. Сервер — MockWebServer, сокет — подставной. */
class DMLiveTest {
    private class FakeSocket(val url: String, val token: String, val sink: LiveSink) : LiveSocket {
        @Volatile
        var closed = false

        val sent = CopyOnWriteArrayList<String>()

        @Volatile
        var accepts = true

        override fun send(text: String): Boolean {
            if (accepts) sent += text
            return accepts
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeConnector : LiveConnector {
        val opened = CopyOnWriteArrayList<FakeSocket>()

        override fun open(url: String, token: String, sink: LiveSink): LiveSocket = FakeSocket(url, token, sink).also { opened += it }
    }

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val connector = FakeConnector()
    private val offline = MutableStateFlow(false)
    private val clock = AtomicLong(1_000_000)

    @Volatile
    private var token: String? = "tok-1"

    @Volatile
    private var me: String? = "me"

    @Volatile
    private var threadsReply = threadsJson()

    @Volatile
    private var messagesReply = """{"messages":[]}"""

    /** Пока ворота закрыты, GET /api/dm/threads висит (запрос уже записан в `requests`); открыл — ответ уходит. */
    @Volatile
    private var threadsGate: CountDownLatch? = null

    @Volatile
    private var messagesGate: CountDownLatch? = null

    @Volatile
    private var messagesCode = 200

    @Volatile
    private var sendReply: MockResponse = MockResponse.Builder().code(201).body(messageJson("m_fixed", "t_1", "me", 7, "привет")).build()

    private val requests = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<String>()

    private fun messageJson(id: String, thread: String, from: String, at: Long, text: String) =
        """{"id":"$id","thread_id":"$thread","from":"$from","text":"$text","attachments":[],"reply_to":null,"sent_at":$at,"edited_at":null,"deleted":false}"""

    private fun threadsJson(unread: Int = 0) =
        """{"threads":[{"id":"t_1","room_id":null,"peer":{"username":"mira","display_name":"Мира"},"last":${messageJson("m_last", "t_1", "mira", 5, "было")},"unread":$unread,"my_read_at":0,"peer_read_at":0}]}"""

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.url.encodedPath}"
                val body = request.body?.utf8().orEmpty()
                bodies += body
                val path = request.url.encodedPath
                if (path == "/api/dm/threads" && request.method == "GET") threadsGate?.await(GATE_TIMEOUT_S, TimeUnit.SECONDS)
                return when {
                    path == "/api/dm/threads" && request.method == "GET" ->
                        if (threadsReply.isEmpty()) MockResponse.Builder().code(500).body("{}").build()
                        else MockResponse.Builder().code(200).body(threadsReply).build()
                    path == "/api/dm/threads" -> MockResponse.Builder().code(200).body("""{"id":"t_9"}""").build()
                    path.endsWith("/messages") && request.method == "GET" -> {
                        messagesGate?.await(GATE_TIMEOUT_S, TimeUnit.SECONDS)
                        MockResponse.Builder().code(messagesCode).body(messagesReply).build()
                    }
                    path.endsWith("/messages") -> sendReply
                    path.endsWith("/read") -> MockResponse.Builder().code(200).body(body).build()
                    else -> MockResponse.Builder().code(404).body("{}").build()
                }
            }
        }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun stop() {
        threadsGate?.countDown()
        messagesGate?.countDown()
        scope.cancel()
        server.close()
    }

    private fun vault() = SessionVault(InMemorySecretStore()).also { it.save("tok-1", """{"login":"me","number":1}""") }

    private fun live(foreground: Boolean = true) = DMLive(
        api = ApiClient(vault(), baseUrl = { server.url("/api").toString() }),
        scope = scope,
        me = { me },
        token = { token },
        baseUrl = { server.url("/api").toString() },
        offline = offline,
        connector = connector,
        now = clock::get,
        newId = { "m_fixed" },
        startsInForeground = foreground,
        pollMs = POLL_MS,
    )

    private fun await(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) fail("не дождались: $what")
            Thread.sleep(10)
        }
    }

    private fun quiet() = Thread.sleep(QUIET_MS)

    private fun threadListRequests() = requests.count { it == "GET /api/dm/threads" }

    private fun greet(socket: FakeSocket) {
        socket.sink.onOpen()
        socket.sink.onText("""{"type":"hello","server_ts":1}""")
    }

    private fun startedLive(): DMLive = live().also {
        it.start()
        await("первый сокет") { connector.opened.size == 1 }
        greet(connector.opened[0])
    }

    // --- сокет и события

    @Test
    fun contactChangeDropsOpenThreadDespiteLateHistoryAndLiveMessages() = runBlocking<Unit> {
        val live = startedLive()
        await("тред") { live.state.value.threads.isNotEmpty() }
        val sink = connector.opened.single().sink
        live.setOpenThread("t_1")
        messagesGate = CountDownLatch(1)
        messagesReply = """{"messages":[${messageJson("lost", "t_1", "mira", 20, "old")}]}"""
        val page = scope.launch { live.loadThread("t_1") }
        await("история") { requests.contains("GET /api/dm/threads/t_1/messages") }
        threadsReply = """{"threads":[]}"""
        sink.onText("""{"type":"social.changed","peer":"mira"}""")
        assertTrue(live.state.value.threads.isEmpty())
        assertTrue(live.state.value.names.isEmpty())
        messagesGate?.countDown()
        page.join()
        sink.onText("""{"type":"dm.message","message":${messageJson("later", "t_1", "mira", 21, "new")}}""")
        await("повтор списка") { threadListRequests() >= 2 }
        assertTrue(live.state.value.messages.isEmpty())
        assertTrue(live.state.value.history.isEmpty())
        assertEquals(0, live.state.value.totalUnread)
        assertFalse(live.send("t_1", "draft", emptyList()))
        assertFalse(requests.contains("POST /api/dm/threads/t_1/messages"))
        threadsReply = threadsJson()
        messagesReply = """{"messages":[]}"""
        sink.onText("""{"type":"social.changed","peer":"mira"}""")
        await("восстановление с сервера") { live.state.value.threads.singleOrNull()?.peer == "mira" }
        assertTrue(live.state.value.hiddenThreads.isEmpty())
    }

    @Test
    fun deniedPageOrDisappearanceOnReconnectClearsLocalThread() = runBlocking<Unit> {
        val live = live()
        live.load()
        assertTrue(live.state.value.messages.isNotEmpty())
        messagesCode = 403
        live.loadThread("t_1")
        assertTrue(live.state.value.messages.isEmpty())
        assertTrue("t_1" in live.state.value.hiddenThreads)
        live.load()
        assertTrue(live.state.value.messages.isNotEmpty())
        threadsReply = """{"threads":[]}"""
        live.load()
        assertTrue(live.state.value.messages.isEmpty())
        assertTrue("t_1" in live.state.value.hiddenThreads)
    }

    @Test
    fun loadsThreadsThenOpensSocketOnBearerUrl() {
        val live = startedLive()
        await("список тредов") { live.state.value.loaded }
        assertEquals(listOf("t_1"), live.state.value.threads.map { it.id })
        assertEquals("Мира", live.state.value.nameOf("mira"))
        assertEquals("ws://localhost:${server.port}/api/live", connector.opened[0].url)
        assertEquals("tok-1", connector.opened[0].token)
        await("connected") { live.connected.value }
    }

    @Test
    fun liveMessageBecomesUnreadAndOpenThreadDoesNotCount() {
        val live = startedLive()
        await("список тредов") { live.state.value.loaded }
        val event = """{"type":"dm.message","message":${messageJson("m_new", "t_1", "mira", 9, "эй")}}"""
        connector.opened[0].sink.onText(event)
        // m_last от Миры тоже не прочитано (курсор 0): считаем по ленте, а серверный счётчик вырос на одно
        assertEquals(2, live.state.value.totalUnread)
        assertEquals(1, live.state.value.serverUnread["t_1"])
        live.setOpenThread("t_1")
        connector.opened[0].sink.onText(event.replace("m_new", "m_new2"))
        assertEquals(1, live.state.value.serverUnread["t_1"])
        assertEquals(listOf("m_last", "m_new", "m_new2"), live.state.value.timeline("t_1").map { it.id })
    }

    @Test
    fun leavingOldThreadDoesNotCloseTheNewOne() {
        val live = startedLive()
        await("список тредов") { live.state.value.loaded }
        // переход тред → тред: новый экран назвал себя раньше, чем старый ушёл
        live.setOpenThread("t_old")
        live.setOpenThread("t_1")
        live.clearOpenThread("t_old")
        val before = live.state.value.serverUnread["t_1"] ?: 0
        connector.opened[0].sink.onText("""{"type":"dm.message","message":${messageJson("m_a", "t_1", "mira", 9, "эй")}}""")
        assertEquals(before, live.state.value.serverUnread["t_1"] ?: 0)

        live.clearOpenThread("t_1")
        connector.opened[0].sink.onText("""{"type":"dm.message","message":${messageJson("m_b", "t_1", "mira", 10, "эй")}}""")
        assertEquals(before + 1, live.state.value.serverUnread["t_1"] ?: 0)
    }

    @Test
    fun sendRawWithoutSocketThrowsNoLive() {
        val live = live()
        val error = assertFailsWith<ApiError> { live.sendRaw("""{"type":"ping"}""") }
        assertEquals(DMLive.NO_LIVE_CODE, error.code)
    }

    @Test
    fun sendRawBeforeHandshakeThrowsAndAfterGoesToSocket() {
        val live = live()
        live.start()
        await("первый сокет") { connector.opened.size == 1 }
        val socket = connector.opened[0]
        assertFailsWith<ApiError> { live.sendRaw("early") }
        socket.sink.onOpen()
        // `Link.socket` привязывается сразу после `connector.open` — даём ему секунду
        await("отправка в открытый сокет") { runCatching { live.sendRaw("""{"type":"ping"}""") }.isSuccess }
        assertEquals(listOf("""{"type":"ping"}"""), socket.sent.toList())
    }

    @Test
    fun sendRawRejectedBySocketThrowsNoLive() {
        val live = startedLive()
        connector.opened[0].accepts = false
        assertEquals(DMLive.NO_LIVE_CODE, assertFailsWith<ApiError> { live.sendRaw("x") }.code)
    }

    @Test
    fun sendRawAfterDisconnectThrows() {
        val live = startedLive()
        live.disconnect()
        assertFailsWith<ApiError> { live.sendRaw("x") }
    }

    @Test
    fun onLiveOpenFiresOnEachOpenOfCurrentSocketOnly() {
        val live = live()
        val opened = AtomicInteger()
        live.hooks = object : DMLiveHooks {
            override fun onLiveOpen() {
                opened.incrementAndGet()
            }
        }
        live.start()
        await("первый сокет") { connector.opened.size == 1 }
        assertEquals(0, opened.get())
        connector.opened[0].sink.onOpen()
        assertEquals(1, opened.get())
        // чужое (уже закрытое нами) соединение хук не зовёт
        live.disconnect()
        connector.opened[0].sink.onOpen()
        assertEquals(1, opened.get())
    }

    @Test
    fun nonDmEventsGoToHooks() {
        val live = startedLive()
        val groups = CopyOnWriteArrayList<JsonObject>()
        val inbox = CopyOnWriteArrayList<JsonObject>()
        live.hooks = object : DMLiveHooks {
            override fun onGroupEvent(event: JsonObject) {
                groups += event
            }

            override fun onInboxItem(item: JsonObject) {
                inbox += item
            }
        }
        connector.opened[0].sink.onText("""{"type":"group.message","message":{"id":"g1","chat_id":"public"}}""")
        connector.opened[0].sink.onText("""{"type":"inbox.item","item":{"id":"i1"}}""")
        assertEquals(1, groups.size)
        assertEquals(1, inbox.size)
        assertEquals(emptyList(), live.state.value.messages.filter { it.id == "g1" })
    }

    @Test
    fun burstOfEventsFromUnknownThreadsReloadsListOnceMore() {
        startedLive()
        await("первый круг кончился") { threadListRequests() >= 2 }
        quiet()
        val before = threadListRequests()
        val gate = CountDownLatch(1)
        threadsGate = gate
        // шесть событий из незнакомых тредов за время одной перезагрузки: одна идущая и одна дозагрузка, а не шесть
        fun unknownThreadEvent(i: Int) =
            connector.opened[0].sink.onText("""{"type":"dm.message","message":${messageJson("m_x$i", "t_new$i", "kai", 20L + i, "эй")}}""")
        unknownThreadEvent(0)
        // первая загрузка точно идёт и висит на воротах — остальные события приходят уже во время неё
        await("перезагрузка началась") { threadListRequests() >= before + 1 }
        for (i in 1 until BURST) unknownThreadEvent(i)
        gate.countDown()
        await("дозагрузка") { threadListRequests() >= before + 2 }
        quiet()
        assertEquals(before + 2, threadListRequests())
        threadsGate = null
    }

    @Test
    fun openSocketMeansNoPolling() {
        startedLive()
        await("первый круг кончился") { threadListRequests() >= 2 }
        val before = threadListRequests()
        quiet()
        assertEquals(before, threadListRequests())
        assertEquals(1, connector.opened.size)
    }

    @Test
    fun failedFirstThreadsLoadIsRetriedEvenWithOpenSocket() {
        threadsReply = ""
        val live = startedLive()
        await("первая загрузка упала") { live.state.value.loadFailed }
        assertFalse(live.state.value.loaded)
        // сокет открыт, но списка нет — круги повторяют запрос
        val before = threadListRequests()
        await("повтор при открытом сокете") { threadListRequests() >= before + 2 }
        assertEquals(1, connector.opened.size)
        threadsReply = threadsJson()
        await("список пришёл") { live.state.value.loaded }
        assertFalse(live.state.value.loadFailed)
        assertEquals(listOf("t_1"), live.state.value.threads.map { it.id })
    }

    @Test
    fun withoutSocketItPollsEveryRound() {
        val live = live()
        live.start()
        await("первый сокет") { connector.opened.size == 1 }
        connector.opened[0].sink.onEnded(null)
        val before = threadListRequests()
        await("опрос повторяется") { threadListRequests() >= before + 3 }
        assertEquals(1, connector.opened.size)
    }

    // --- офлайн, фон, выход

    @Test
    fun offlineClosesSocketAtOnceAndStopsRequests() {
        val live = startedLive()
        await("connected") { live.connected.value }
        offline.value = true
        await("сокет закрыт") { connector.opened[0].closed }
        assertFalse(live.connected.value)
        quiet()
        val requestsAfter = requests.size
        quiet()
        assertEquals(requestsAfter, requests.size)
        assertEquals(1, connector.opened.size)
        assertFalse(live.available)
    }

    @Test
    fun comingBackOnlineReopensSocketWithoutWaitingForTheNextRound() {
        startedLive()
        offline.value = true
        await("сокет закрыт") { connector.opened[0].closed }
        offline.value = false
        await("новый сокет") { connector.opened.size == 2 }
    }

    @Test
    fun backgroundClosesSocketAndStopsLoop() {
        val live = startedLive()
        live.setForeground(false)
        await("сокет закрыт") { connector.opened[0].closed }
        quiet()
        val requestsAfter = requests.size
        quiet()
        assertEquals(requestsAfter, requests.size)
        live.setForeground(true)
        await("сокет снова") { connector.opened.size == 2 }
    }

    @Test
    fun keepHoldsSocketOpenInBackground() {
        val live = startedLive()
        live.keep(true)
        live.setForeground(false)
        quiet()
        assertFalse(connector.opened[0].closed)
        assertEquals(1, connector.opened.size)
        assertTrue(live.connected.value)
    }

    @Test
    fun keepOpensSocketInBackgroundWhenStarted() {
        val live = live(foreground = false)
        live.start()
        quiet()
        assertEquals(0, connector.opened.size)
        live.keep(true)
        await("сокет в фоне") { connector.opened.size == 1 }
    }

    @Test
    fun releasingKeepInBackgroundClosesSocket() {
        val live = startedLive()
        live.keep(true)
        live.setForeground(false)
        quiet()
        live.keep(false)
        await("сокет закрыт") { connector.opened[0].closed }
        assertFalse(live.connected.value)
    }

    @Test
    fun releasingKeepInForegroundLeavesSocketAlone() {
        val live = startedLive()
        live.keep(true)
        live.keep(false)
        quiet()
        assertFalse(connector.opened[0].closed)
    }

    @Test
    fun signedOutDropsKeep() {
        val live = startedLive()
        live.keep(true)
        live.setForeground(false)
        live.stopAndForget()
        await("сокет закрыт") { connector.opened[0].closed }
        live.start()
        quiet()
        assertEquals(1, connector.opened.size)
    }

    @Test
    fun openAfterDisconnectDoesNotMarkConnected() {
        val live = live()
        live.start()
        await("первый сокет") { connector.opened.size == 1 }
        val sink = connector.opened[0].sink
        live.disconnect()
        sink.onOpen()
        assertFalse(live.connected.value)
        assertFailsWith<ApiError> { live.sendRaw("x") }
    }

    @Test
    fun doesNotStartWhileAppIsInBackground() {
        val live = live(foreground = false)
        live.start()
        quiet()
        assertEquals(0, requests.size)
        assertEquals(0, connector.opened.size)
        live.setForeground(true)
        await("сокет") { connector.opened.size == 1 }
    }

    @Test
    fun signedOutClosesSocketAndForgetsEverything() {
        val live = startedLive()
        await("список тредов") { live.state.value.loaded }
        live.stopAndForget()
        await("сокет закрыт") { connector.opened[0].closed }
        assertEquals(DMState(), live.state.value)
        quiet()
        val requestsAfter = requests.size
        quiet()
        assertEquals(requestsAfter, requests.size)
    }

    @Test
    fun otherAccountDoesNotSeeThePreviousOnesThreads() = runBlocking {
        val live = startedLive()
        await("список тредов") { live.state.value.loaded }
        me = "bob"
        threadsReply = ""
        live.load()
        // чужих тредов нет; список нового аккаунта не ответил — это видно флагом, а не вечным «Загружаю…»
        assertEquals(DMState(me = "bob", loadFailed = true), live.state.value)
    }

    // --- переподключение

    @Test
    fun brokenSocketWaitsOutThePauseThenReconnects() {
        val live = startedLive()
        connector.opened[0].sink.onEnded(null)
        assertFalse(live.connected.value)
        val polled = threadListRequests()
        await("опрос без сокета") { threadListRequests() > polled + 1 }
        assertEquals(1, connector.opened.size)
        clock.addAndGet(2_100)
        await("переподключение") { connector.opened.size == 2 }
    }

    @Test
    fun pauseResetsAfterServerAnswers() {
        startedLive()
        connector.opened[0].sink.onEnded(null)
        clock.addAndGet(2_100)
        await("второй сокет") { connector.opened.size == 2 }
        greet(connector.opened[1])
        connector.opened[1].sink.onEnded(null)
        clock.addAndGet(2_100)
        await("третий сокет через 2 с, не 4") { connector.opened.size == 3 }
    }

    @Test
    fun pauseGrowsWhileServerKeepsRefusing() {
        startedLive()
        connector.opened[0].sink.onEnded(null)
        clock.addAndGet(2_100)
        await("второй сокет") { connector.opened.size == 2 }
        connector.opened[1].sink.onEnded(1008)
        clock.addAndGet(2_100)
        quiet()
        assertEquals(2, connector.opened.size)
        clock.addAndGet(2_000)
        await("третий сокет после 4 с") { connector.opened.size == 3 }
    }

    @Test
    fun revokedSessionIsNotRetriedUntilTokenChanges() {
        startedLive()
        connector.opened[0].sink.onEnded(4401)
        clock.addAndGet(600_000)
        quiet()
        assertEquals(1, connector.opened.size)
        token = "tok-2"
        await("сокет с новым токеном") { connector.opened.size == 2 }
        assertEquals("tok-2", connector.opened[1].token)
    }

    @Test
    fun closingByUsDoesNotCountAsFailure() {
        val live = startedLive()
        live.disconnect()
        connector.opened[0].sink.onEnded(1001)
        await("сокет снова без паузы") { connector.opened.size == 2 }
    }

    // --- запросы

    @Test
    fun sendPutsDraftInTheTimelineAndKeepsServerAnswer() = runBlocking {
        val live = startedLive()
        val sent = live.send("t_1", "привет", listOf(DMAttachment.Track("sc:1", "T", "A", null)), replyTo = "m_last")
        assertTrue(sent)
        assertEquals(listOf("m_last", "m_fixed"), live.state.value.timeline("t_1").map { it.id })
        val body = bodies[requests.indexOf("POST /api/dm/threads/t_1/messages")]
        assertTrue("\"id\":\"m_fixed\"" in body && "\"reply_to\":\"m_last\"" in body && "\"kind\":\"track\"" in body, body)
    }

    @Test
    fun busyServerRequiresManualRetryWithTheSameMessageAndAttachment() = runBlocking {
        val live = startedLive()
        val composer = com.folzy.sonar.features.social.MessageDraft()
        composer.text = "привет"
        composer.track = com.folzy.sonar.core.model.Track(ref = "sc:22", title = "T", artist = "A")
        val first = checkNotNull(composer.begin())
        assertEquals(null, composer.begin())
        sendReply = MockResponse.Builder().code(503).body("""{"error":{"code":"busy","message":"Позже"}}""").build()
        composer.finish(first, live.send("t_1", first.text, first.attachments, id = first.id))
        val path = "POST /api/dm/threads/t_1/messages"
        assertEquals(1, requests.count { it == path })
        assertEquals("привет", composer.text)
        assertEquals("sc:22", composer.track?.ref)
        assertEquals(listOf("m_last"), live.state.value.timeline("t_1").map { it.id })
        val again = checkNotNull(composer.begin())
        assertEquals(first, again)
        sendReply = MockResponse.Builder().code(201).body(messageJson(again.id, "t_1", "me", 7, "привет")).build()
        val sent = live.send("t_1", again.text, again.attachments, id = again.id)
        assertTrue(sent)
        composer.finish(again, sent)
        assertEquals("", composer.text)
        assertEquals(null, composer.track)
        val posts = requests.indices.filter { requests[it] == path }.map { bodies[it] }
        assertEquals(2, posts.size)
        assertEquals(posts.first(), posts.last())
        assertEquals(1, live.state.value.timeline("t_1").count { it.id == first.id })
        composer.text = first.text
        assertTrue(composer.begin()?.id != first.id)
    }

    @Test
    fun cancellationRemovesOptimisticBubbleAndKeepsDraftForManualRetry() = runBlocking {
        val live = startedLive()
        sendReply = MockResponse.Builder().code(201).body(messageJson("m_slow", "t_1", "me", 7, "позже"))
            .bodyDelay(500, TimeUnit.MILLISECONDS).build()
        val composer = com.folzy.sonar.features.social.MessageDraft()
        composer.text = "позже"
        val attempt = checkNotNull(composer.begin())
        val pending = scope.launch {
            try {
                live.send("t_1", attempt.text, attempt.attachments, id = attempt.id)
            } finally {
                composer.finish(attempt, false)
            }
        }
        await("запрос начат") { requests.contains("POST /api/dm/threads/t_1/messages") }
        pending.cancel()
        pending.join()
        assertEquals(listOf("m_last"), live.state.value.timeline("t_1").map { it.id })
        assertEquals(attempt, composer.begin())
        assertEquals(1, requests.count { it == "POST /api/dm/threads/t_1/messages" })
    }

    @Test
    fun failedSendRemovesDraftAndSetsError() = runBlocking {
        val live = startedLive()
        sendReply = MockResponse.Builder().code(403).body("""{"error":{"code":"not_allowed","message":"Нельзя писать этому человеку"}}""").build()
        assertFalse(live.send("t_1", "привет", emptyList()))
        assertEquals(listOf("m_last"), live.state.value.timeline("t_1").map { it.id })
        assertTrue(live.lastError.value != null)
        live.clearError()
        assertEquals(null, live.lastError.value)
    }

    @Test
    fun readMovesCursorAndPostsIt() = runBlocking {
        val live = startedLive()
        await("список тредов") { live.state.value.loaded }
        threadsReply = threadsJson(unread = 3)
        live.load()
        assertEquals(3, live.state.value.totalUnread)
        live.setOpenThread("t_1")
        val message = messageJson("m_last", "t_1", "mira", 5, "было")
        messagesReply = """{"messages":[$message],"has_older":true,"unread_before":true}"""
        live.loadThread("t_1")
        assertEquals(3, live.state.value.totalUnread)
        assertFalse(requests.contains("POST /api/dm/threads/t_1/read"))
        messagesReply = """{"messages":[${messageJson("m_older", "t_1", "mira", 4, "раньше")}],"has_older":false,"unread_before":false}"""
        live.loadThread("t_1", older = true)
        assertEquals(0, live.state.value.totalUnread)
        assertEquals(5L, live.state.value.threads.single().myReadAt)
        assertTrue(bodies[requests.indexOf("POST /api/dm/threads/t_1/read")].contains("\"at\":5"))
    }

    @Test
    fun openThreadByNickCleansItAndRemembersTheThread() = runBlocking {
        val live = startedLive()
        val id = live.open("  @Mira ")
        assertEquals("t_9", id)
        assertTrue(bodies[requests.indexOf("POST /api/dm/threads")].contains("\"username\":\"mira\""))
        await("лента открытого") { requests.contains("GET /api/dm/threads/t_9/messages") }
    }

    private companion object {
        const val POLL_MS = 40L
        const val QUIET_MS = 250L
        const val GATE_TIMEOUT_S = 5L
        const val BURST = 6
    }
}
