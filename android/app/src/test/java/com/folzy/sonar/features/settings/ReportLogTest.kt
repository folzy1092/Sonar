package com.folzy.sonar.features.settings

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.storage.InMemorySecretStore
import com.folzy.sonar.features.account.Translate
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReportLogTest {
    private val plain: Translate = { key, params -> params.entries.fold(key) { text, (name, value) -> text.replace("{$name}", value) } }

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

    private fun sender(base: () -> String? = { server.url("/api").toString() }) =
        ReportSender(ApiClient(vault, baseUrl = base, onSessionEnded = { ended += it }))

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    // --- журнал: обрезка и секреты

    @Test
    fun tailKeepsWholeTextWhenItFits() {
        assertEquals("a\nb", ReportLog.tail("a\nb", 10))
    }

    @Test
    fun tailStartsFromLineBoundaryAndFitsLimit() {
        val text = "first line\nsecond line\nthird line"
        val cut = ReportLog.tail(text, 20)
        assertEquals("third line", cut)
        assertTrue(cut.toByteArray().size <= 20)
    }

    @Test
    fun tailDoesNotSplitMultibyteLetterWithoutNewlines() {
        val text = "я".repeat(50)
        val cut = ReportLog.tail(text, 21)
        assertTrue(cut.toByteArray(Charsets.UTF_8).size <= 21)
        assertTrue(cut.isNotEmpty())
        assertTrue(cut.all { it == 'я' }, "в обрезке нет битых символов")
    }

    @Test
    fun redactMasksBearerOauthKeyValuesAndJwt() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijklmnop"
        val text = """
            Authorization: Bearer abc.def-123
            header OAuth y0_AgAAAAAA
            https://api/x?token=secret123&a=1
            {"password":"hunter2hunter2","login":"ann"}
            jwt $jwt end
        """.trimIndent()
        val out = ReportLog.redact(text)
        assertFalse(out.contains("abc.def-123"), out)
        assertFalse(out.contains("y0_AgAAAAAA"), out)
        assertFalse(out.contains("secret123"), out)
        assertFalse(out.contains("hunter2"), out)
        assertFalse(out.contains(jwt), out)
        assertTrue(out.contains("a=1"), "обычные поля остаются")
        assertTrue(out.contains("\"login\":\"ann\""), "логин не токен")
    }

    @Test
    fun redactMasksExactSessionTokenAnywhere() {
        val token = "tok-ZXY987654321"
        val out = ReportLog.redact("запрос $token завершён; ещё раз $token", listOf(token))
        assertFalse(out.contains(token))
        assertEquals("запрос *** завершён; ещё раз ***", out)
    }

    @Test
    fun redactMasksServiceKeysByShapeAndCookieHeaders() {
        val text = """
            GET https://api-v2.soundcloud.com/me?client_id=SCclient123456&limit=5
            {"oauth_token":"2-293847-oauth-value","client_id":"jsonClient987654"}
            access_token=y0_AccessValue sp_dc=AQCspdcValue123 ok
            Cookie: sp_dc=AQCline1; sp_key=lineKey2; theme=dark
            Set-Cookie: session=SetCookieValue9; Path=/
        """.trimIndent()
        val out = ReportLog.redact(text)
        for (leak in listOf("SCclient123456", "2-293847-oauth-value", "jsonClient987654", "y0_AccessValue", "AQCspdcValue123", "AQCline1", "lineKey2", "theme=dark", "SetCookieValue9")) {
            assertFalse(out.contains(leak), "$leak просочился: $out")
        }
        assertTrue(out.contains("limit=5"), "обычные поля остаются")
        assertTrue(out.contains("Cookie: ***"), out)
    }

    @Test
    fun redactMasksServiceCredentialValuesByExactValue() {
        val snapshot = listOf(
            MusicCore.ServiceKeys(mapOf("client_id" to "plainClientId1", "oauth_token" to "2-plain-oauth"), "me"),
            MusicCore.ServiceKeys(mapOf("token" to "y0_plainYandex", "empty" to "", "none" to null), null),
        )
        val secrets = ReportLog.serviceSecrets(snapshot)

        assertEquals(listOf("plainClientId1", "2-plain-oauth", "y0_plainYandex"), secrets)
        val out = ReportLog.redact("ушло plainClientId1, потом 2-plain-oauth и y0_plainYandex в тексте без ключей", secrets)
        assertEquals("ушло ***, потом *** и *** в тексте без ключей", out)
    }

    @Test
    fun journalTextMasksServiceSecretsInHeaderAndLog() {
        val out = ReportLog.journalText("шапка secretValue1", "лог secretValue1 конец", secrets = listOf("secretValue1"))
        assertFalse(out.contains("secretValue1"), out)
    }

    @Test
    fun journalTextCutsTailBeforeRedactingAndStillFitsLimit() {
        val log = (1..3000).joinToString("\n") { "строка $it token=a" }
        val text = ReportLog.journalText("шапка", log, maxBytes = 2048)
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= 2048, "после редакции строки длиннее, лимит держится")
        assertTrue(text.contains("строка 3000 token=***"), text.takeLast(80))
    }

    @Test
    fun redactIgnoresTooShortSecrets() {
        assertEquals("a b c", ReportLog.redact("a b c", listOf("b")))
    }

    @Test
    fun journalTextAlwaysKeepsHeaderAndFitsLimit() {
        val log = (1..2000).joinToString("\n") { "строка $it token=abcdef$it" }
        val text = ReportLog.journalText("Sonar 1.0 (7)", log, maxBytes = 4096)
        assertTrue(text.startsWith("Sonar 1.0 (7)\n"))
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= 4096)
        assertTrue(text.contains("строка 2000"), "остаётся конец журнала")
        assertFalse(text.contains("abcdef2000"), "и он закрыт")
    }

    @Test
    fun journalTextWithEmptyLogStillHasHeader() {
        assertEquals("шапка\n", ReportLog.journalText("шапка", ""))
    }

    // --- подпись, имя, тело, код

    @Test
    fun headerCaptionAndFileName() {
        val header = ReportLog.header("1.2.0", 14, "Android 15", "Google Pixel 9", stampMs = 0L)
        assertTrue(header.contains("Sonar 1.2.0 (14)"), header)
        assertTrue(header.contains("Android 15"), header)
        assertTrue(header.contains("Google Pixel 9"), header)
        assertTrue(header.contains("1970-01-01 00:00:00"), header)

        assertEquals("📤 Журнал из «О приложении» · Android · Sonar 1.2.0 (14)\nустройство dev-1", ReportLog.caption("1.2.0", 14, "dev-1"))
        assertEquals("📤 Журнал из «О приложении» · Android · Sonar 1.2.0", ReportLog.caption("1.2.0", null, null))
        assertEquals("sonar-14-1700000000.log", ReportLog.fileName(14, 1_700_000_000L))
        assertEquals("sonar-?-5.log", ReportLog.fileName(null, 5L))
    }

    @Test
    fun bodyHasAllFieldsAndOmitsMissingDeviceId() {
        val full = ReportLog.body("cap", "n.log", "text", "1.0", "dev")
        assertEquals(setOf("caption", "name", "log", "platform", "version", "device_id"), full.keys)
        assertEquals("android", full["platform"]!!.jsonPrimitive.content)
        assertEquals(setOf("caption", "name", "log", "platform", "version"), ReportLog.body("c", "n", "l", "1.0", null).keys)
    }

    @Test
    fun codeParsedFromResponseOrNull() {
        assertEquals("SN-ABCDE", ReportLog.code("""{"code":" SN-ABCDE ","expires_at":1}""".toByteArray()))
        assertNull(ReportLog.code("""{"code":""}""".toByteArray()))
        assertNull(ReportLog.code("""{"ok":true}""".toByteArray()))
        assertNull(ReportLog.code("не json".toByteArray()))
        assertNull(ReportLog.code(ByteArray(0)))
    }

    @Test
    fun copiedHintNamesTheCode() {
        assertEquals("Код SN-ABCDE скопирован — вставь его в обращение", ReportLog.copiedHint("SN-ABCDE", plain))
    }

    // --- тексты ошибок

    @Test
    fun failureTextByKind() {
        assertEquals(ReportLog.SESSION_ENDED, ReportLog.failureText(ApiError(401, "unauthorized", "x"), plain))
        assertEquals(ReportLog.TOO_MANY, ReportLog.failureText(ApiError(429, "too_many", "x"), plain))
        assertEquals(ApiError.CONNECTION_HINT, ReportLog.failureText(ApiError.network("таймаут"), plain))
        assertEquals(ApiError.SERVER_RESPONSE_HINT, ReportLog.failureText(ApiError(500, "server", "x"), plain))
        assertEquals(ReportLog.FAILED, ReportLog.failureText(IOException("boom"), plain))
        assertFailsWith<CancellationException> { ReportLog.failureText(CancellationException("стоп"), plain) }
    }

    // --- отправка (MockWebServer)

    @Test
    fun sendsPostToReportsAndReturnsCodeWithoutSession() = runBlocking {
        server.enqueue(reply(200, """{"code":"SN-K7M2Q","expires_at":1700000000}"""))

        val code = sender().send("cap", "sonar-1-2.log", "лог", "1.0", "dev-1")

        val request = server.takeRequest()
        assertEquals("SN-K7M2Q", code)
        assertEquals("POST", request.method)
        assertEquals("/api/reports", request.url.encodedPath)
        assertNull(request.headers["Authorization"], "без входа журнал уходит без токена")
        val body = SonarJson.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertEquals("cap", body["caption"]!!.jsonPrimitive.content)
        assertEquals("sonar-1-2.log", body["name"]!!.jsonPrimitive.content)
        assertEquals("лог", body["log"]!!.jsonPrimitive.content)
        assertEquals("android", body["platform"]!!.jsonPrimitive.content)
        assertEquals("1.0", body["version"]!!.jsonPrimitive.content)
        assertEquals("dev-1", body["device_id"]!!.jsonPrimitive.content)
        Unit
    }

    @Test
    fun sendsSessionTokenWhenSignedIn() = runBlocking {
        vault.save("tok-1", """{"login":"ann","number":1}""")
        server.enqueue(reply(200, """{"code":"SN-AAAAA"}"""))

        sender().send("c", "n", "l", "1.0", null)

        assertEquals("Bearer tok-1", server.takeRequest().headers["Authorization"])
        Unit
    }

    @Test
    fun responseWithoutCodeIsAnError() {
        server.enqueue(reply(200, """{"expires_at":1}"""))
        val error = assertFailsWith<ApiError> { runBlocking { sender().send("c", "n", "l", "1.0", null) } }
        assertEquals("no_code", error.code)
        assertEquals(ReportLog.NO_CODE_MESSAGE, error.message)
    }

    @Test
    fun unauthorizedEndsSessionAndIsReported() {
        vault.save("tok-1", """{"login":"ann","number":1}""")
        server.enqueue(reply(401, """{"error":{"code":"unauthorized","message":"Нужна авторизация"}}"""))
        val error = assertFailsWith<ApiError> { runBlocking { sender().send("c", "n", "l", "1.0", null) } }
        assertEquals(ApiError.Kind.UNAUTHORIZED, error.kind)
        assertEquals(1, ended.size)
        assertEquals(ReportLog.SESSION_ENDED, ReportLog.failureText(error, plain))
    }

    @Test
    fun tooManyReportsIs429() {
        server.enqueue(reply(429, """{"error":{"code":"too_many","message":"Слишком много"}}"""))
        val error = assertFailsWith<ApiError> { runBlocking { sender().send("c", "n", "l", "1.0", null) } }
        assertEquals(429, error.status)
        assertEquals(ReportLog.TOO_MANY, ReportLog.failureText(error, plain))
    }

    @Test
    fun networkFailureIsNetworkError() {
        server.close()
        val error = assertFailsWith<ApiError> { runBlocking { sender().send("c", "n", "l", "1.0", null) } }
        assertEquals(ApiError.Kind.NETWORK, error.kind)
        assertEquals(ApiError.CONNECTION_HINT, ReportLog.failureText(error, plain))
    }

    // --- кнопка

    @Test
    fun controllerGoesSendingThenSentAndCallsOnSent() {
        val scope = TestScope(UnconfinedTestDispatcher())
        val sentCodes = mutableListOf<String>()
        val controller = ReportLogController(scope, job = { "SN-12345" }, onSent = { sentCodes += it }, translate = plain)
        assertEquals(LogSend.Idle, controller.state.value)

        controller.send()

        assertEquals(LogSend.Sent("SN-12345"), controller.state.value)
        assertEquals(listOf("SN-12345"), sentCodes)
    }

    @Test
    fun controllerShowsReadableErrorAndAllowsRetry() {
        val scope = TestScope(UnconfinedTestDispatcher())
        var attempt = 0
        val controller = ReportLogController(scope, job = {
            attempt++
            if (attempt == 1) throw ApiError.network("DNS") else "SN-OK"
        }, translate = plain)

        controller.send()
        val failed = assertIs<LogSend.Failed>(controller.state.value)
        assertEquals(ApiError.CONNECTION_HINT, failed.text)

        controller.send()
        assertEquals(LogSend.Sent("SN-OK"), controller.state.value)
    }

    @Test
    fun controllerIgnoresSecondTapWhileSending() {
        val scope = TestScope() // стандартный диспетчер не запускает задачу, пока не позовём advance
        var runs = 0
        val controller = ReportLogController(scope, job = { runs++; "SN-1" }, translate = plain)

        controller.send()
        controller.send()
        assertEquals(LogSend.Sending, controller.state.value)
        scope.testScheduler.advanceUntilIdle()

        assertEquals(1, runs)
        assertEquals(LogSend.Sent("SN-1"), controller.state.value)
    }
}
