package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.YandexLogin.Poll
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before

class YandexLoginTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() {
        server.close()
    }

    private fun json(text: String): JsonElement = SonarJson.parseToJsonElement(text)

    private fun base() = server.url("/").toString().trimEnd('/')

    private fun enqueue(code: Int, body: String) = server.enqueue(MockResponse.Builder().code(code).body(body).build())

    private val code = YandexLogin.DeviceCode("d1", "ABC123", "https://ya.ru/device", expiresIn = 300, interval = 2)

    @Test
    fun deviceCodeAndPoll() {
        val parsed = assertNotNull(
            YandexLogin.parseDeviceCode(
                json("""{"device_code": "d1", "user_code": "ABC123", "verification_url": "https://ya.ru/device", "expires_in": 300, "interval": 1}"""),
            ),
        )
        assertEquals("ABC123", parsed.userCode)
        assertEquals(2, parsed.interval, "не чаще раза в 2 с")
        assertNull(YandexLogin.parseDeviceCode(json("""{"error": "invalid_client"}""")))
        assertEquals(Poll.Pending, YandexLogin.parsePoll(json("""{"error": "authorization_pending"}""")))
        assertEquals(Poll.SlowDown, YandexLogin.parsePoll(json("""{"error": "slow_down"}""")))
        assertEquals(Poll.Token("y0_x"), YandexLogin.parsePoll(json("""{"access_token": "y0_x", "token_type": "bearer"}""")))
        assertIs<Poll.Failed>(YandexLogin.parsePoll(json("""{"error": "expired_token"}""")))
    }

    @Test
    fun deviceCodeDefaults() {
        val parsed = assertNotNull(YandexLogin.parseDeviceCode(json("""{"device_code": "d", "user_code": "u"}""")))
        assertEquals("https://ya.ru/device", parsed.url)
        assertEquals(300, parsed.expiresIn)
        assertEquals(5, parsed.interval)
    }

    @Test
    fun pollFailures() {
        assertEquals(Poll.Failed("Вход отменён"), YandexLogin.parsePoll(json("""{"error": "access_denied"}""")))
        assertEquals(Poll.Failed("Яндекс не пустил: boom"), YandexLogin.parsePoll(json("""{"error": "boom"}""")))
        assertEquals(Poll.Pending, YandexLogin.parsePoll(json("{}")))
        assertEquals(Poll.Pending, YandexLogin.parsePoll(json("""{"access_token": ""}""")))
    }

    @Test
    fun startSendsDeviceFormAndParsesCode() = runBlocking {
        enqueue(200, """{"device_code": "d1", "user_code": "ABC123", "interval": 5}""")

        val result = YandexLogin.start("dev-1", base())

        val request = server.takeRequest()
        assertEquals("/device/code", request.url.encodedPath)
        assertEquals("POST", request.method)
        assertEquals(
            "client_id=${YandexLogin.CLIENT_ID}&device_id=dev-1&device_name=Sonar+%28Android%29",
            request.body!!.utf8(),
        )
        assertEquals("ABC123", result.userCode)
    }

    @Test
    fun startWithoutCodeSaysUnavailable() {
        enqueue(400, """{"error": "invalid_client"}""")

        val error = assertFailsWith<ServiceError> { runBlocking { YandexLogin.start("dev-1", base()) } }

        assertEquals("Яндекс: вход по коду сейчас недоступен — вставь токен", error.message)
    }

    @Test
    fun startWithNonJsonErrorBodySaysUnavailable() {
        enqueue(502, "<html>bad gateway</html>")

        val error = assertFailsWith<ServiceError> { runBlocking { YandexLogin.start("dev-1", base()) } }

        assertEquals("Яндекс: вход по коду сейчас недоступен — вставь токен", error.message)
    }

    @Test
    fun waitTokenPollsUntilConfirmed() = runBlocking {
        enqueue(400, """{"error": "authorization_pending"}""")
        enqueue(400, """{"error": "slow_down"}""")
        enqueue(200, """{"access_token": "y0_secret", "token_type": "bearer"}""")
        val pauses = mutableListOf<Long>()

        val token = YandexLogin.waitToken(code, base(), pause = { pauses += it })

        assertEquals("y0_secret", token)
        assertEquals(listOf(2_000L, 2_000L, 4_000L), pauses, "slow_down прибавляет 2 с")
        val first = server.takeRequest()
        assertEquals("/token", first.url.encodedPath)
        assertEquals(
            "grant_type=device_code&code=d1&client_id=${YandexLogin.CLIENT_ID}&client_secret=${YandexLogin.CLIENT_SECRET}",
            first.body!!.utf8(),
        )
    }

    @Test
    fun waitTokenSurvivesBrokenAnswers() = runBlocking {
        enqueue(502, "<html>")
        enqueue(200, """{"access_token": "y0_ok"}""")

        assertEquals("y0_ok", YandexLogin.waitToken(code, base(), pause = {}))
    }

    @Test
    fun waitTokenFailsOnDenied() {
        enqueue(400, """{"error": "access_denied"}""")

        val error = assertFailsWith<ServiceError> { runBlocking { YandexLogin.waitToken(code, base(), pause = {}) } }

        assertEquals("Вход отменён", error.message)
    }

    @Test
    fun waitTokenExpiresByDeadline() {
        var clock = 0L
        val error = assertFailsWith<ServiceError> {
            runBlocking {
                YandexLogin.waitToken(code, base(), now = { clock }, pause = { clock += 400_000 })
            }
        }

        assertEquals("Код устарел — нажми «Войти через Яндекс» ещё раз", error.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun cancellingStopsWaiting() = runBlocking {
        val result = withTimeoutOrNull(300) { YandexLogin.waitToken(code.copy(interval = 30), base()) }

        assertNull(result)
        assertTrue(server.requestCount == 0)
    }
}
