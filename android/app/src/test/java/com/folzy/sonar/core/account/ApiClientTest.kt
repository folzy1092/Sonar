package com.folzy.sonar.core.account

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

class ApiClientTest {
    @Serializable
    private data class Me(val login: String, val number: Int)

    private lateinit var server: MockWebServer
    private lateinit var vault: SessionVault
    private val ended = mutableListOf<ApiError>()

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
        vault = SessionVault(InMemorySecretStore())
        ended.clear()
    }

    @After
    fun stop() {
        OfflineFlag.set(false)
        server.close()
    }

    private fun client(base: () -> String? = { server.url("/api").toString() }) =
        ApiClient(vault, baseUrl = base, onSessionEnded = { synchronized(ended) { ended += it } })

    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private fun errorBody(code: String, message: String, extra: String = "") =
        """{"error":{"code":"$code","message":"$message"$extra}}"""

    private fun dispatch(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
    }

    // --- запрос

    @Test
    fun sendsBearerTokenQueryAndJsonBodyUnderApiPath() = runBlocking {
        vault.save("tok-1", """{"login":"ann","number":1}""")
        server.enqueue(json(200, """{"login":"ann","number":7,"extra":true}"""))

        val body = ApiClient.obj("old" to JsonPrimitive("a b"), "n" to JsonPrimitive(2))
        val me = client().send("PATCH", "me/devices/x y", Me.serializer(), query = listOf("q" to "a+b я"), body = body)

        val request = server.takeRequest()
        assertEquals(Me("ann", 7), me)
        assertEquals("PATCH", request.method)
        assertEquals("/api/me/devices/x%20y", request.url.encodedPath)
        assertTrue(request.url.encodedQuery!!.contains("q=a%2Bb"), request.url.encodedQuery)
        assertEquals("Bearer tok-1", request.headers["Authorization"])
        assertEquals("application/json", request.headers["Accept"])
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/json"))
        assertEquals("""{"old":"a b","n":2}""", request.body!!.utf8())
    }

    @Test
    fun noTokenMeansNoAuthorizationHeader() = runBlocking {
        server.enqueue(json(200, """{"login":"a","number":1}"""))

        client().send("GET", "me", Me.serializer())

        assertNull(server.takeRequest().headers["Authorization"])
    }

    @Test
    fun postWithoutBodySendsEmptyBodyAndNoContentResponseIsFine() = runBlocking {
        vault.save("tok", "{}")
        server.enqueue(MockResponse.Builder().code(204).build())

        client().call("POST", "auth/logout")

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals(0, request.body!!.size)
    }

    @Test
    fun bodyIsEncodedFromSerializable() {
        val body = ApiClient.encode(Me.serializer(), Me("ann", 3))

        assertEquals("""{"login":"ann","number":3}""", SonarJson.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), body))
    }

    @Test
    fun serverOffThrowsWithoutRequest() = runBlocking {
        val error = assertFailsWith<ApiError> { client(base = { null }).send("GET", "me", Me.serializer()) }

        assertEquals(ApiError.Kind.SERVER_OFF, error.kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun pingIsTrueOnlyOnSuccessAndNeverSendsToken() = runBlocking {
        vault.save("tok", "{}")
        server.enqueue(json(200, "{}"))
        server.enqueue(json(502, "bad gateway"))

        assertTrue(client().ping())
        assertFalse(client().ping())

        val first = server.takeRequest()
        assertEquals("/api/health", first.url.encodedPath)
        assertNull(first.headers["Authorization"])
    }

    // --- ошибки

    @Test
    fun clientErrorKeepsServerCodeAndText() = runBlocking {
        server.enqueue(json(409, errorBody("login_taken", "Логин уже занят")))

        val error = assertFailsWith<ApiError> { client().call("POST", "auth/register") }

        assertEquals(409, error.status)
        assertEquals("login_taken", error.code)
        assertEquals("Логин уже занят", error.text())
        assertEquals(ApiError.Kind.CLIENT, error.kind)
        assertFalse(error.endsSession)
    }

    @Test
    fun wrongPasswordWithoutSessionIsClientErrorAndDoesNotEndAnything() = runBlocking {
        server.enqueue(json(401, errorBody("bad_credentials", "Неверный логин или пароль")))

        val error = assertFailsWith<ApiError> { client().call("POST", "auth/login") }

        assertEquals("bad_credentials", error.code)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun serverErrorsWithoutEnvelopeGetDefaultTexts() = runBlocking {
        server.enqueue(json(502, "<html>Bad Gateway</html>"))
        server.enqueue(json(429, ""))
        server.enqueue(json(418, "teapot"))
        server.enqueue(json(401, "nope"))

        val gateway = assertFailsWith<ApiError> { client().call("GET", "x") }
        val limit = assertFailsWith<ApiError> { client().call("GET", "x") }
        val other = assertFailsWith<ApiError> { client().call("GET", "x") }
        val unauthorized = assertFailsWith<ApiError> { client().call("GET", "x") }

        assertEquals(ApiError.Kind.SERVER, gateway.kind)
        assertEquals(ApiError.SERVER_RESPONSE_HINT, gateway.text())
        assertEquals("http_502", gateway.code)
        assertEquals("Слишком много попыток, попробуй позже", limit.text())
        assertEquals("Ошибка сервера (418)", other.text())
        assertEquals(ApiError.Kind.UNAUTHORIZED, unauthorized.kind)
    }

    @Test
    fun envelopeMissingMessageFallsBackToStatusText() {
        val error = ApiError.fromResponse(500, """{"error":{"code":"boom"}}""")

        assertEquals("http_500", error.code)
        assertEquals(ApiError.Kind.SERVER, error.kind)
    }

    @Test
    fun brokenSuccessBodyIsBadResponse() = runBlocking {
        server.enqueue(json(200, "это не json"))
        server.enqueue(json(200, """{"login":1}"""))

        val first = assertFailsWith<ApiError> { client().send("GET", "me", Me.serializer()) }
        val second = assertFailsWith<ApiError> { client().send("GET", "me", Me.serializer()) }

        assertEquals(ApiError.Kind.BAD_RESPONSE, first.kind)
        assertEquals(ApiError.Kind.BAD_RESPONSE, second.kind)
    }

    @Test
    fun offlineModeIsNetworkErrorWithReasonAndNoRequest() = runBlocking {
        OfflineFlag.set(true)

        val error = assertFailsWith<ApiError> { client().call("GET", "me") }

        assertEquals(ApiError.Kind.NETWORK, error.kind)
        assertEquals(ApiError.OFFLINE_HINT, error.text())
        assertEquals("офлайн-режим", error.detail)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun refusedConnectionIsNetworkErrorAndKeepsSession() = runBlocking {
        vault.save("tok", "{}")
        val base = server.url("/api").toString()
        server.close()

        val error = assertFailsWith<ApiError> { client(base = { base }).call("GET", "me") }

        assertEquals(ApiError.Kind.NETWORK, error.kind)
        assertEquals(ApiError.CONNECTION_HINT, error.text())
        assertEquals("нет соединения с узлом", error.detail)
        assertEquals("tok", vault.token)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun noActiveNetworkAfterTransportErrorOffersWifiNotVpn() = runBlocking {
        val base = server.url("/api").toString()
        server.close()
        val disconnected = ApiClient(vault, baseUrl = { base }, noActiveNetwork = { true })
        val error = assertFailsWith<ApiError> { disconnected.call("GET", "me") }
        assertEquals(ApiError.NO_NETWORK_HINT, error.text())
        assertFalse(error.endsSession)
    }

    @Test
    fun socketTimeoutReadsAsTimeoutReason() {
        val reason = ApiError.reasonOf(java.net.SocketTimeoutException())

        assertEquals("таймаут", reason)
    }

    // --- сессия

    @Test
    fun revokedSessionSignsOutOnce() = runBlocking {
        vault.save("tok", """{"login":"ann","number":1}""")
        server.enqueue(json(401, errorBody("unauthorized", "Нужен вход")))

        val error = assertFailsWith<ApiError> { client().call("GET", "me") }

        assertTrue(error.isUnauthorized)
        assertNull(vault.token)
        assertNull(vault.userJson)
        assertEquals(listOf("unauthorized"), ended.map { it.code })
    }

    @Test
    fun parallelRequestsThatGet401TogetherEndSessionOnce() = runBlocking {
        vault.save("tok", "{}")
        dispatch {
            MockResponse.Builder().code(401).body(errorBody("unauthorized", "Нужен вход")).bodyDelay(150, TimeUnit.MILLISECONDS).build()
        }
        val api = client()

        val results = (1..4).map { async { runCatching { api.call("GET", "me/devices") } } }.awaitAll()

        assertTrue(results.all { (it.exceptionOrNull() as? ApiError)?.isUnauthorized == true })
        assertEquals(4, server.requestCount)
        assertEquals(1, ended.size)
        assertNull(vault.token)
    }

    @Test
    fun lateRevocationOfOldSessionDoesNotKillNewLogin() = runBlocking {
        vault.save("old", "{}")
        dispatch {
            // пока шёл запрос со старой сессией, в приложение вошли заново
            vault.save("new", """{"login":"bob","number":2}""")
            json(401, errorBody("unauthorized", "Нужен вход"))
        }

        assertFailsWith<ApiError> { client().call("GET", "me") }

        assertEquals("new", vault.token)
        assertTrue(ended.isEmpty())
    }

    @Test
    fun banEndsSessionAndCarriesTermAndReason() = runBlocking {
        vault.save("tok", "{}")
        server.enqueue(json(403, errorBody("account_banned", "Учётная запись заблокирована", ""","until":1796000000000,"reason":"спам"""")))

        val error = assertFailsWith<ApiError> { client().call("GET", "me") }

        assertEquals(ApiError.Kind.BANNED, error.kind)
        assertEquals(1796000000000L, error.until)
        assertEquals("спам", error.reason)
        assertNull(vault.token)
        assertEquals(1, ended.size)
        assertEquals(1796000000000L, ended.single().until)
    }

    @Test
    fun foreverBanHasNoTerm() {
        val error = ApiError.fromResponse(403, errorBody("account_banned", "Заблокирована", ""","until":null,"reason":null"""))

        assertTrue(error.isBanned)
        assertNull(error.until)
        assertNull(error.reason)
    }

    @Test
    fun otherForbiddenKeepsSession() = runBlocking {
        vault.save("tok", "{}")
        server.enqueue(json(403, errorBody(ApiError.SESSION_TOO_NEW_CODE, "Вход был недавно")))

        val error = assertFailsWith<ApiError> { client().call("DELETE", "me/devices/x") }

        assertEquals(ApiError.SESSION_TOO_NEW_CODE, error.code)
        assertFalse(error.endsSession)
        assertEquals("tok", vault.token)
        assertTrue(ended.isEmpty())
    }

    // --- страницы

    @Test
    fun getPageReadsItemsAndNumericCursor() = runBlocking {
        server.enqueue(json(200, """{"count":3,"tracks":["a","b"],"next":2}"""))
        server.enqueue(json(200, """{"count":3,"tracks":["c"],"next":null}"""))

        val first = client().getPage("public/users/ann/likes", String.serializer(), listOf("after" to "0", "limit" to "50"), itemsKey = "tracks")
        val last = client().getPage("public/users/ann/likes", String.serializer(), itemsKey = "tracks")

        assertEquals(listOf("a", "b"), first.items)
        assertEquals("2", first.next)
        assertEquals(listOf("c"), last.items)
        assertNull(last.next)
        assertEquals("after=0&limit=50", server.takeRequest().url.encodedQuery)
    }

    @Test
    fun collectPagesWalksCursorsUntilLast() = runBlocking {
        dispatch { request ->
            when (request.url.queryParameter("before")) {
                null -> json(200, """{"items":["1","2"],"next_before":"20:x"}""")
                "20:x" -> json(200, """{"items":["3"],"next_before":"10:y"}""")
                else -> json(200, """{"items":["4"],"next_before":null}""")
            }
        }
        val api = client()

        val all = ApiClient.collectPages { cursor ->
            api.getPage("web/purchases", String.serializer(), listOfNotNull(cursor?.let { "before" to it }), nextKey = "next_before")
        }

        assertEquals(listOf("1", "2", "3", "4"), all)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun collectPagesStopsOnRepeatedCursor() = runBlocking {
        val error = assertFailsWith<ApiError> {
            ApiClient.collectPages { Page(listOf("x"), next = "same") }
        }

        assertEquals(ApiError.Kind.BAD_RESPONSE, error.kind)
    }

    @Test
    fun collectPagesStopsAtLimit() = runBlocking {
        var n = 0
        val error = assertFailsWith<ApiError> {
            ApiClient.collectPages(maxPages = 5) { Page(listOf("x"), next = "${n++}") }
        }

        assertEquals(ApiError.Kind.BAD_RESPONSE, error.kind)
        assertEquals(5, n)
    }

    @Test
    fun badPageBodyIsBadResponse() = runBlocking {
        server.enqueue(json(200, """{"items":"не список"}"""))

        val error = assertFailsWith<ApiError> { client().getPage("x", String.serializer()) }

        assertEquals(ApiError.Kind.BAD_RESPONSE, error.kind)
    }

    // --- адрес

    @Test
    fun serverAddressResolution() {
        assertEquals("https://try-sonar.ru/api", ServerAddress.resolve(null))
        assertEquals("https://try-sonar.ru/api", ServerAddress.resolve("  "))
        assertEquals("https://dev.example.org/api", ServerAddress.resolve(" https://dev.example.org/api/ "))
        assertEquals("http://10.0.2.2:8080/api", ServerAddress.resolve("http://10.0.2.2:8080/api"))
        assertNull(ServerAddress.resolve("ftp://example.org"))
        assertNull(ServerAddress.resolve("не адрес"))
    }
}
