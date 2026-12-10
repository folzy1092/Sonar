package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.ApiHttp
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.QueueDispatcher
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test

// Порт `HTTPSyncPagingTests`, `SyncMassDeleteTransportTests` и HTTP-частей `SyncBlobTests` (iPhone) на MockWebServer.

class HttpSyncTransportTest {
    private companion object {
        const val TEST_TIMEOUT_SECONDS = 120L
    }

    private lateinit var server: MockWebServer
    private lateinit var vault: SessionVault
    private val ended = mutableListOf<ApiError>()

    @Before
    fun start() {
        OfflineFlag.set(false)
        // пустая очередь — сразу 404, а не молчание до таймаута клиента
        server = MockWebServer().apply {
            dispatcher = QueueDispatcher().apply { setFailFast(true) }
            start()
        }
        vault = SessionVault(InMemorySecretStore())
        vault.save("tok-1", """{"login":"ann","number":1}""")
        ended.clear()
    }

    @After
    fun stop() {
        OfflineFlag.set(false)
        server.close()
    }

    /** Свой клиент с большим запасом по таймаутам: общий `ApiHttp.client` (15 с на чтение) под нагрузкой сборок рвал тест («Нет связи»). */
    private val slackClient: OkHttpClient = ApiHttp.client.newBuilder()
        .connectTimeout(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    private fun transport() = HttpSyncTransport(
        ApiClient(
            vault,
            baseUrl = { server.url("/api").toString() },
            client = slackClient,
            onSessionEnded = { synchronized(ended) { ended += it } },
        ),
    )

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

    private fun notFound() = json("""{"error":{"code":"not_found","message":"нет"}}""", 404)

    private fun dispatch(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
    }

    private fun RecordedRequest.param(name: String): String? = url.queryParameter(name)

    private fun op(key: String = "sc:1") = SyncOp("a:like:$key:1", "like", key, JsonNull, clientTs = 7, rev = 1)

    // --- push

    @Test
    fun pushPostsOpsWithBearerAndNoFlagByDefault() = runBlocking {
        server.enqueue(json("""{"applied":["a:like:sc:1:1"]}"""))

        val reply = transport().push(listOf(op()))

        val request = server.takeRequest()
        assertEquals(listOf("a:like:sc:1:1"), reply.applied)
        assertEquals("POST", request.method)
        assertEquals("/api/sync/push", request.url.encodedPath)
        assertEquals("Bearer tok-1", request.headers["Authorization"])
        val body = SonarJson.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertNull(body["allow_mass_delete"], "обычный push поля не пишет")
        val sent = body.getValue("ops").jsonArray.single().jsonObject
        assertEquals("a:like:sc:1:1", sent.getValue("op_id").jsonPrimitive.content)
        assertEquals(JsonNull, sent.getValue("value"), "удаление — явный null")
        assertEquals(7L, sent.getValue("client_ts").jsonPrimitive.content.toLong())
        assertNull(sent["rev"], "локальный rev на сервер не едет")
    }

    @Test
    fun pushWritesMassDeleteFlagOnlyWhenAsked() = runBlocking {
        server.enqueue(json("""{"applied":["a"]}"""))
        server.enqueue(json("""{"applied":["a"]}"""))

        transport().push(listOf(op()), allowMassDelete = false)
        transport().push(listOf(op()), allowMassDelete = true)

        val plain = SonarJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        val explicit = SonarJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertFalse("allow_mass_delete" in plain)
        assertEquals(JsonPrimitive(true), explicit["allow_mass_delete"])
    }

    // --- pull

    @Test
    fun pullFollowsMorePagesWithSmallBlocks() = runBlocking {
        val pages = mapOf(
            "0" to """{"rev":2,"changes":[{"type":"like","key":"sc:1","value":null,"rev":1},{"type":"like","key":"sc:2","value":null,"rev":2}],"more":true}""",
            "2" to """{"rev":7,"changes":[{"type":"like","key":"sc:3","value":null,"rev":3}],"more":false}""",
        )
        dispatch { request ->
            assertEquals("/api/sync/pull", request.url.encodedPath)
            assertEquals("32768", request.param("max_bytes"), "порция — 32 КБ")
            assertEquals("1", request.param("blobs"))
            json(pages[request.param("since")] ?: """{"rev":0,"changes":[]}""")
        }

        val reply = transport().pull(since = 0)

        assertEquals(listOf("sc:1", "sc:2", "sc:3"), reply.changes.map { it.key })
        assertEquals(7L, reply.rev)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun pullKeepsWhatCameWhenLaterPageFails() = runBlocking {
        val first = """{"rev":2,"changes":[{"type":"like","key":"sc:1","value":null,"rev":1},{"type":"like","key":"sc:2","value":null,"rev":2}],"more":true}"""
        dispatch { request -> if (request.param("since") == "0") json(first) else json("{}", 500) }

        val reply = transport().pull(since = 0)

        assertEquals(listOf("sc:1", "sc:2"), reply.changes.map { it.key })
        assertEquals(2L, reply.rev)
    }

    @Test
    fun pullFirstPageFailureIsAnError() = runBlocking {
        dispatch { json("{}", 500) }

        val error = assertFailsWith<ApiError> { transport().pull(since = 2) }

        assertEquals(500, error.status)
    }

    @Test
    fun pullStopsAfterMaxPages() = runBlocking {
        dispatch { request ->
            val since = request.param("since")!!.toLong()
            json("""{"rev":${since + 1},"changes":[],"more":true}""")
        }

        val reply = transport().pull(since = 0)

        assertEquals(HttpSyncTransport.MAX_PAGES, server.requestCount)
        assertEquals(HttpSyncTransport.MAX_PAGES.toLong(), reply.rev)
    }

    // --- plays

    @Test
    fun playsPostsListAndReturnsAccepted() = runBlocking {
        server.enqueue(json("""{"accepted":2}"""))

        val accepted = transport().plays(
            listOf(PlayUpload("sc:1", 1000, 200_000, context = "wave"), PlayUpload("sc:2", 2000, 30_000)),
        )

        val request = server.takeRequest()
        assertEquals(2, accepted)
        assertEquals("/api/plays", request.url.encodedPath)
        val plays = SonarJson.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("plays").jsonArray
        assertEquals("sc:1", plays[0].jsonObject.getValue("ref").jsonPrimitive.content)
        assertEquals(1000L, plays[0].jsonObject.getValue("played_at").jsonPrimitive.content.toLong())
        assertEquals(200_000, plays[0].jsonObject.getValue("listened_ms").jsonPrimitive.content.toInt())
        assertEquals("wave", plays[0].jsonObject.getValue("context").jsonPrimitive.content)
        assertNull(plays[1].jsonObject["context"], "нет контекста — поля нет")
    }

    // --- snapshot

    @Test
    fun snapshotPageAsksAfterAndBlocksAndFillsNextWhenServerIsOld() = runBlocking {
        dispatch { request ->
            assertEquals("/api/sync/snapshot", request.url.encodedPath)
            assertEquals("32768", request.param("max_bytes"))
            assertEquals("1", request.param("blobs"))
            assertEquals("5", request.param("after"))
            json("""{"rev":9,"changes":[{"type":"setting","key":"a","value":1,"rev":6},{"type":"setting","key":"b","value":2,"rev":8}]}""")
        }

        val page = transport().snapshotPage(after = 5)

        assertEquals(8L, page.next, "старый сервер next не шлёт — берём самый большой rev страницы")
        assertFalse(page.more)
        assertEquals(9L, page.rev)
        assertEquals(listOf("a", "b"), page.changes.map { it.key })
    }

    @Test
    fun snapshotCollectsPagesInOrder() = runBlocking {
        dispatch { request ->
            when (request.param("after")) {
                "0" -> json("""{"rev":5,"changes":[{"type":"setting","key":"a","value":1,"rev":1}],"next":1,"more":true}""")
                "1" -> json("""{"rev":9,"changes":[{"type":"setting","key":"b","value":2,"rev":9}],"next":9,"more":false}""")
                else -> notFound()
            }
        }

        val all = transport().snapshot()

        assertEquals(listOf("a", "b"), all.changes.map { it.key })
        assertEquals(9L, all.rev)
    }

    @Test
    fun snapshotWithoutPagingFieldsIsOnePage() = runBlocking {
        server.enqueue(json("""{"rev":4,"changes":[{"type":"setting","key":"a","value":1,"rev":4}]}"""))

        val all = transport().snapshot()

        assertEquals(listOf("a"), all.changes.map { it.key })
        assertEquals(4L, all.rev)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun stuckSnapshotPagingThrows() = runBlocking {
        dispatch { json("""{"rev":5,"changes":[],"next":0,"more":true}""") }

        assertFailsWith<SyncError.BadPaging> { transport().snapshot() }
        Unit
    }

    // --- blob

    @Test
    fun blobPartSendsRangeOnlyWhenAsked() = runBlocking {
        server.enqueue(MockResponse.Builder().code(200).body("whole").build())
        server.enqueue(MockResponse.Builder().code(206).body("part").build())

        val whole = transport().blobPart("abc-DEF_1", null)
        val part = transport().blobPart("abc-DEF_1", 0..12287)

        val first = server.takeRequest()
        val second = server.takeRequest()
        assertEquals("whole", whole.decodeToString())
        assertEquals("part", part.decodeToString())
        assertEquals("/api/sync/blob/abc-DEF_1", first.url.encodedPath)
        assertNull(first.headers["Range"])
        assertEquals("bytes=0-12287", second.headers["Range"])
    }

    @Test
    fun unsafeBlobNameNeverReachesTheNetwork() = runBlocking {
        for (name in listOf("../x", "a/b", "", "a.b", "a".repeat(129))) {
            val error = assertFailsWith<ApiError>(name) { transport().blobPart(name, null) }
            assertEquals("bad_response", error.code)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun blobMissingOnServerIs404ApiError() = runBlocking {
        server.enqueue(notFound())

        val error = assertFailsWith<ApiError> { transport().blobPart("abc", null) }

        assertEquals(404, error.status)
    }

    /** Движок и HTTP вместе: крупная картинка идёт двумя `Range`, sha сходится, значение ложится в хранилище. */
    @Test
    fun engineFetchesBlobByTwoRangesOverHttp() = runBlocking {
        val (data, sha) = blobBody(20_000)
        val ranges = mutableListOf<String>()
        dispatch { request ->
            val range = request.headers["Range"]
            synchronized(ranges) { ranges += range ?: "-" }
            val parts = range?.removePrefix("bytes=")?.split("-")?.map { it.toInt() }
            if (parts == null) {
                MockResponse.Builder().code(200).body(okio.Buffer().write(data)).build()
            } else {
                val chunk = data.copyOfRange(parts[0], minOf(parts[1] + 1, data.size))
                MockResponse.Builder().code(206).body(okio.Buffer().write(chunk)).build()
            }
        }
        val adapter = MapAdapter()
        val engine = SyncEngine("ios", listOf(adapter), blobDir = tempDir(), retryPauseMs = 0)
        engine.apply(listOf(blobStub(sha, data.size, rev = 3)))

        val done = engine.fetchBlobs(transport())

        assertEquals(1, done)
        assertEquals(listOf("bytes=0-12287", "bytes=12288-${data.size - 1}"), ranges)
        assertEquals(JsonPrimitive("a".repeat(20_000)), adapter.values["profile.avatar"])
    }

    // --- сессия

    @Test
    fun unauthorizedEndsSessionAndSurfacesAsApiError() = runBlocking {
        server.enqueue(json("""{"error":{"code":"unauthorized","message":"Сессия закончилась"}}""", 401))

        val error = assertFailsWith<ApiError> { transport().pull(since = 0) }

        assertEquals(ApiError.Kind.UNAUTHORIZED, error.kind)
        assertNull(vault.token, "сессия стёрта")
        assertEquals(listOf("unauthorized"), ended.map { it.code })
    }

    @Test
    fun unauthorizedOnPushKeepsOpsPendingInEngine() = runBlocking {
        server.enqueue(json("""{"error":{"code":"unauthorized","message":"нет"}}""", 401))
        val adapter = MapAdapter().apply { fill(0..1) }
        val engine = SyncEngine("dev", listOf(adapter), file = File(tempDir(), "sync.json"), blobDir = tempDir(), retryPauseMs = 0)

        val error = assertFailsWith<ApiError> { engine.syncOnce(transport()) }

        assertEquals(ApiError.Kind.UNAUTHORIZED, error.kind)
        assertEquals(2, engine.pendingCount, "не отправилось — осталось")
        assertTrue(engine.pendingOps().ops.isNotEmpty())
    }
}
