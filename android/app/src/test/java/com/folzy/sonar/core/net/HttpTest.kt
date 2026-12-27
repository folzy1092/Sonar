package com.folzy.sonar.core.net

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class HttpTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() {
        OfflineFlag.set(false)
        server.close()
    }

    private fun base(path: String = "/") = server.url(path).toString()

    @Test
    fun getJsonParsesBodyAndSendsQueryAndHeaders() = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"collection":[{"id":42}],"next":"a+b"}""").build())

        val json = Http.getJson(base("/search"), query = listOf("q" to "a+b я"), headers = mapOf("X-Test" to "1"))

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("1", request.headers["X-Test"])
        assertTrue(request.url.encodedQuery!!.contains("q=a%2Bb"), request.url.encodedQuery)
        assertEquals("a+b", json["next"].string)
    }

    @Test
    fun postJsonSendsJsonBody() = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"ok":"yes"}""").build())

        val json = Http.postJson(base("/x"), JsonObject(mapOf("n" to JsonPrimitive(1))))

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/json"))
        assertEquals("""{"n":1}""", request.body!!.utf8())
        assertEquals("yes", json["ok"].string)
    }

    @Test
    fun postFormEncodesFields() = runBlocking {
        server.enqueue(MockResponse.Builder().body("{}").build())

        Http.postForm(base("/token"), listOf("grant" to "a b", "name" to "Яндекс&+"))

        val request = server.takeRequest()
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/x-www-form-urlencoded"))
        assertEquals("grant=a+b&name=%D0%AF%D0%BD%D0%B4%D0%B5%D0%BA%D1%81%26%2B", request.body!!.utf8())
    }

    @Test
    fun emptyBodyIsJsonNull() = runBlocking {
        server.enqueue(MockResponse.Builder().code(200).build())
        assertTrue(Http.getJson(base()) is kotlinx.serialization.json.JsonNull)
    }

    @Test
    fun errorStatusThrowsHttpStatusWithBody() {
        server.enqueue(MockResponse.Builder().code(404).body("nope").build())

        val error = assertFailsWith<HttpStatus> { runBlocking { Http.getJson(base()) } }

        assertEquals(404, error.code)
        assertEquals("nope", error.body)
        assertEquals(
            "SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)",
            error.toServiceError("SoundCloud").message,
        )
    }

    @Test
    fun strictOfflineNeverReachesTransportForAnyPlaybackRequest() = runBlocking {
        val routes = listOf("cover", "lyrics", "telemetry", "update", "queue", "blend")
        val hits = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val transport = Http.client.newBuilder().addInterceptor { chain ->
            hits.add(chain.request().url.encodedPath)
            throw IOException("test transport")
        }.build()
        val lyrics = com.folzy.sonar.core.lyrics.HttpLyricsTransport(transport)
        for (offline in listOf(false, true, false)) {
            OfflineFlag.set(offline)
            hits.clear()
            for (route in routes) {
                val url = base("/$route")
                val request = when (route) {
                    "telemetry" -> Http.post(url, Http.form(emptyList()))
                    "blend" -> Http.get(url, headers = mapOf("Range" to "bytes=0-2047"))
                    else -> Http.get(url)
                }
                val error = assertFailsWith<IOException> {
                    if (route == "lyrics") lyrics.send(request, 2_000)
                    else Http.data(request, transport)
                }
                if (offline) assertIs<OfflineException>(error)
                else assertEquals("test transport", error.message)
            }
            assertEquals(if (offline) emptyList() else routes.map { "/$it" }, hits.toList())
            assertEquals(if (offline) routes.size else 0, OfflineFlag.blocked)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun offlineGuardBlocksRequestBeforeNetwork() {
        server.enqueue(MockResponse.Builder().body("{}").build())
        OfflineFlag.set(true)

        val error = assertFailsWith<OfflineException> { runBlocking { Http.getJson(base()) } }

        assertIs<IOException>(error)
        assertEquals("Нет сети", error.message)
        assertEquals(0, server.requestCount)
        assertEquals(1, OfflineFlag.blocked)
    }

    @Test
    fun requestsFlowAgainAfterOfflineTurnedOff() = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"a":"b"}""").build())
        OfflineFlag.set(true)
        OfflineFlag.set(false)

        assertEquals("b", Http.getJson(base())["a"].string)
        assertEquals(0, OfflineFlag.blocked)
    }

    @Test
    fun derivedClientKeepsOfflineGuard() {
        OfflineFlag.set(true)
        val derived = Http.client.newBuilder().build()

        assertFailsWith<OfflineException> { runBlocking { Http.data(Http.get(base()), derived) } }

        assertEquals(0, server.requestCount)
    }

    @Test
    fun cancellingCoroutineCancelsTheCall() = runBlocking {
        server.enqueue(MockResponse.Builder().body("{}").headersDelay(10, TimeUnit.SECONDS).build())
        val started = System.nanoTime()

        val result = withTimeoutOrNull(300) { Http.getJson(base()) }

        assertNull(result)
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
    }

    @Test
    fun urlBuilderRejectsGarbage() {
        val error = assertFailsWith<ServiceError> { Http.url("не адрес") }
        assertEquals("Неверный адрес: не адрес", error.message)
    }
}
