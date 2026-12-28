package com.folzy.sonar.core.account

import com.folzy.sonar.core.importer.FakeImportBackend
import com.folzy.sonar.core.importer.ImportBackend
import com.folzy.sonar.core.importer.PlaylistImport
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.onboarding.OnboardingHooks
import com.folzy.sonar.core.share.SettingsProfileInbox
import com.folzy.sonar.core.storage.InMemorySecretStore
import com.folzy.sonar.core.storage.PlaylistStore
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

class AccountStoreTest {
    private lateinit var server: MockWebServer
    private lateinit var vault: SessionVault
    private lateinit var store: AccountStore
    private var serverOn = true
    private var nowMs = 1_000L
    private val seen = mutableListOf<String>()
    private val events = mutableListOf<SessionEvent>()
    private var collector: Job? = null

    private val userJson = """{"id":"u1","login":"ann","username":"ann","display_name":"Ann","has_password":false}"""

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
        vault = SessionVault(InMemorySecretStore())
        serverOn = true
        nowMs = 1_000L
        seen.clear()
        events.clear()
        store = newStore()
        subscribe()
    }

    @After
    fun stop() {
        collector?.cancel()
        OfflineFlag.set(false)
        server.close()
    }

    private class RecordingOnboarding : OnboardingHooks {
        val calls = mutableListOf<String>()

        override fun markCreatedHere() {
            calls += "mark"
        }

        override fun unmarkCreatedHere() {
            calls += "unmark"
        }

        /** Что видел стор в момент вызова: «вошёл» уже опубликован или ещё нет. */
        var signedInAtBegin: Boolean? = null
        var probe: (() -> Boolean)? = null

        override fun beginFirstSync() {
            signedInAtBegin = probe?.invoke()
            calls += "begin"
        }

        override fun reset() {
            calls += "reset"
        }
    }

    private val onboarding = RecordingOnboarding()

    private fun newStore(onBoundary: () -> Unit = {}, base: () -> String? = { server.url("/api").toString() }): AccountStore {
        lateinit var created: AccountStore
        val client = ApiClient(vault, baseUrl = base, onSessionEnded = { created.sessionEnded(it) })
        created = AccountStore(
            vault = vault,
            api = AccountAPI(client),
            device = { DeviceInfo.descriptor(it, "Test phone", "Android 15", "1.0", 7) },
            enabled = { serverOn },
            pollIntervalMs = 5,
            now = { nowMs },
            onboarding = { onboarding },
            onSessionBoundary = onBoundary,
        )
        return created
    }

    /** События уходят только подписанным: подписываемся сразу, на `Unconfined`, чтобы не терять первое. */
    private fun subscribe() {
        collector?.cancel()
        collector = CoroutineScopeForTest.launch { store.events.toList(events) }
    }

    private object CoroutineScopeForTest : kotlinx.coroutines.CoroutineScope {
        override val coroutineContext = Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob()

        fun launch(block: suspend () -> Unit): Job = launch(start = CoroutineStart.UNDISPATCHED) { block() }
    }

    private fun reply(code: Int, body: String = "") = MockResponse.Builder().code(code).body(body).build()

    private fun errorBody(code: String, message: String, extra: String = "") =
        """{"error":{"code":"$code","message":"$message"$extra}}"""

    private fun dispatch(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += "${request.method} ${request.url.encodedPath.removePrefix("/api/")}"
                return handler(request)
            }
        }
    }

    private fun authResult(session: String = "tok-1") = """{"session":"$session","user":$userJson}"""

    private fun saveSession(token: String = "tok-old") = vault.save(token, userJson)

    // --- вход

    @Test
    fun loginMakesSignedInStateSavesTokenAndSendsNormalizedLoginWithDevice() = runBlocking {
        var body: JsonObject? = null
        dispatch { request ->
            body = com.folzy.sonar.core.model.SonarJson.parseToJsonElement(request.body!!.utf8()).jsonObject
            reply(200, authResult())
        }

        store.login("  Ann ", "secret-pass")

        assertEquals("tok-1", vault.token)
        val state = assertIs<AccountState.SignedIn>(store.state.value)
        assertEquals("ann", state.user.login)
        assertEquals("ann", body!!["login"]!!.jsonPrimitive.content)
        assertEquals("secret-pass", body!!["password"]!!.jsonPrimitive.content)
        assertEquals("android", body!!["device"]!!.jsonObject["platform"]!!.jsonPrimitive.content)
        assertEquals(vault.deviceId, body!!["device"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(listOf<SessionEvent>(SessionEvent.SignedIn(state.user)), events)
        assertTrue(vault.user(AccountUser.serializer())!!.login == "ann")
    }

    @Test
    fun settingsChooserAndConfirmAreBoundToOneSessionNotJustTheAccountId() = runBlocking {
        store = newStore(onBoundary = SettingsProfileInbox::invalidate)
        var accountJson = userJson
        dispatch { req ->
            if (req.url.encodedPath.endsWith("/me")) reply(200, accountJson)
            else reply(200, """{"session":"session","user":$accountJson}""")
        }
        store.login("ann", "password")
        val fromA = SettingsProfileInbox.begin()
        assertTrue(SettingsProfileInbox.offer(fromA, mapOf("genre" to "rap")))
        val shownA = SettingsProfileInbox.preview.value!!
        store.refreshMe()
        assertTrue(SettingsProfileInbox.current(fromA), "ordinary /me refresh is not a new session")
        store.signedOut()
        assertNull(SettingsProfileInbox.preview.value)
        accountJson = userJson.replace("u1", "u2")
        store.login("second", "password")
        val fromB = SettingsProfileInbox.begin()
        accountJson = userJson
        store.login("ann", "password")
        assertFalse(SettingsProfileInbox.offer(fromA, mapOf("genre" to "rap")))
        assertFalse(SettingsProfileInbox.offer(fromB, mapOf("genre" to "rap")))
        assertFalse(SettingsProfileInbox.take(shownA) { error("old preview persisted") })
        val beforeRelogin = SettingsProfileInbox.begin()
        store.login("ann", "password")
        assertFalse(SettingsProfileInbox.current(beforeRelogin), "a new session for the same ID also invalidates")
    }

    @Test
    fun serviceTransferChecksSessionAfterLastProviderResponseAndBeforeLocalCommit() = runBlocking {
        val dir = Files.createTempDirectory("library-owner").toFile()
        val file = dir.resolve("collections.json")
        val library = PlaylistStore(file, writer = Executor { it.run() })
        val item = ServicePlaylist("scpl:1", "Список", "Исполнитель")
        val source = FakeImportBackend(playlists = mapOf(item.ref to listOf(FakeImportBackend.soundCloud(1))))
        var response = userJson
        dispatch { request ->
            reply(200, if (request.url.encodedPath.endsWith("/me")) response else """{"session":"s","user":$response}""")
        }
        suspend fun transfer(afterRead: suspend () -> Unit) {
            val owner = store.ownerGeneration.value
            val backend = object : ImportBackend by source {
                override suspend fun playlist(ref: String): PlaylistContents {
                    val resolved = source.playlist(ref)
                    afterRead()
                    return resolved
                }
            }
            PlaylistImport.transfer(item, backend, library) { edit -> store.withCurrentOwner(owner, edit) }
        }
        try {
            assertFailsWith<CancellationException> { transfer { store.login("ann", "password") } }
            assertFailsWith<CancellationException> {
                transfer {
                    response = userJson.replace("u1", "u2")
                    store.login("second", "password")
                }
            }
            assertFailsWith<CancellationException> {
                transfer {
                    response = userJson
                    store.login("ann", "password")
                    response = userJson.replace("u1", "u2")
                    store.login("second", "password")
                }
            }
            assertTrue(library.playlists.value.isEmpty())
            assertFalse(file.exists())
            transfer { store.refreshMe() }
            assertEquals(item.ref, PlaylistStore(file).playlists.value.single().sourceRef)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun oldProfileCannotOverwriteAnotherOrReopenedSession() = runBlocking {
        for (next in listOf("u2", "u1")) {
            val ready = java.util.concurrent.CountDownLatch(1)
            val resume = java.util.concurrent.CountDownLatch(1)
            var first = true
            dispatch { request ->
                if (request.url.encodedPath.endsWith("/me")) {
                    ready.countDown()
                    check(resume.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    reply(200, userJson.replace("Ann", "Previous"))
                } else if (first) {
                    first = false
                    reply(200, authResult())
                } else {
                    // Даже при повторном входе с той же строкой сессии результат относится к прежнему входу.
                    reply(200, authResult().replace("u1", next).replace("Ann", "Current"))
                }
            }
            store.login("ann", "secret-pass")
            val late = launch(Dispatchers.IO) { store.refreshMe() }
            try {
                assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS))
                store.signedOut()
                store.login("ann", "secret-pass")
            } finally {
                resume.countDown()
            }
            late.join()
            assertEquals(next, store.user?.id)
            assertEquals("Current", store.user?.displayName)
            assertEquals(store.user, newStore().user)
            store.signedOut()
        }
    }

    @Test
    fun ownerGenerationDetectsLogoutAndReloginWithoutRetiringOnProfileRefresh() = runBlocking {
        dispatch { request -> reply(200, if (request.url.encodedPath.endsWith("/me")) userJson else authResult()) }
        val anonymous = store.ownerGeneration.value
        store.login("ann", "secret-pass")
        val first = store.ownerGeneration.value
        assertTrue(first > anonymous)
        store.refreshMe()
        assertEquals(first, store.ownerGeneration.value)
        assertEquals(7, store.withCurrentOwner(first) { 7 })
        store.signedOut()
        store.login("ann", "secret-pass")
        val second = store.ownerGeneration.value
        assertTrue(second > first)
        assertNull(store.withCurrentOwner(first) { error("old draft wrote into the next session") })
        // Explicit sign-in with the same ID still creates a fresh session; a routine /me does not.
        store.login("ann", "secret-pass")
        assertTrue(store.ownerGeneration.value > second)
    }

    @Test
    fun wrongPasswordKeepsSignedOutAndRethrowsServerText() = runBlocking {
        dispatch { reply(401, errorBody("invalid_credentials", "Неверный логин или пароль")) }

        val error = assertFailsWith<ApiError> { store.login("ann", "wrong-pass") }

        assertEquals("invalid_credentials", error.code)
        assertEquals(AccountState.SignedOut, store.state.value)
        assertNull(vault.token)
        assertTrue(events.isEmpty())
    }

    @Test
    fun banOnLoginGivesBannedStateWithTermAndReason() = runBlocking {
        dispatch { reply(403, errorBody("account_banned", "banned", ""","until":1900000000000,"reason":"  спам  """")) }

        val error = assertFailsWith<ApiError> { store.login("ann", "secret-pass") }

        assertTrue(error.isBanned)
        assertEquals("Учётная запись заблокирована", error.message)
        assertEquals(1_900_000_000_000L, error.until)
        assertEquals(AccountState.Banned(BanInfo(1_900_000_000_000L, "спам")), store.state.value)
        assertNull(vault.token)
    }

    @Test
    fun banThenSuccessfulLoginClearsBan() = runBlocking {
        dispatch { reply(403, errorBody("account_banned", "banned")) }
        assertFailsWith<ApiError> { store.login("ann", "secret-pass") }
        assertTrue(BanInfo(null, null) == (store.state.value as AccountState.Banned).info)

        dispatch { reply(200, authResult()) }
        store.login("ann", "secret-pass")

        assertTrue(store.state.value is AccountState.SignedIn)
    }

    @Test
    fun registerRejectsBadInputWithoutRequest() = runBlocking {
        dispatch { reply(200, authResult()) }

        val shortLogin = assertFailsWith<ApiError> { store.register("ab", "secret-pass") }
        val shortPassword = assertFailsWith<ApiError> { store.register("ann", "short") }

        assertEquals(AccountValidation.LOGIN_LENGTH_PROBLEM, shortLogin.message)
        assertEquals(AccountValidation.PASSWORD_LENGTH_PROBLEM, shortPassword.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun registerSignsIn() = runBlocking {
        dispatch { reply(200, authResult("tok-reg")) }

        store.register("ann", "secret-pass")

        assertEquals(listOf("POST auth/register"), seen)
        assertEquals("tok-reg", vault.token)
    }

    @Test
    fun registerMarksAccountAsCreatedHereBeforeTheRequest() = runBlocking {
        var markedBeforeRequest = false
        dispatch {
            markedBeforeRequest = onboarding.calls == listOf("mark")
            reply(200, authResult())
        }

        store.register("ann", "secret-pass")

        assertTrue(markedBeforeRequest, "метка ставится до запроса")
        assertEquals(listOf("mark", "begin"), onboarding.calls)
    }

    @Test
    fun failedRegisterTakesTheMarkOff() = runBlocking {
        dispatch { reply(409, errorBody("login_taken", "Логин занят")) }

        assertFailsWith<ApiError> { store.register("ann", "secret-pass") }

        assertEquals(listOf("mark", "unmark"), onboarding.calls)
    }

    @Test
    fun invalidRegistrationNeverMarksTheAccount() = runBlocking {
        assertFailsWith<ApiError> { store.register("ab", "1") }

        assertTrue(onboarding.calls.isEmpty())
    }

    @Test
    fun loginDoesNotMarkTheAccount() = runBlocking {
        dispatch { reply(200, authResult()) }

        store.login("ann", "secret-pass")

        assertEquals(listOf("begin"), onboarding.calls)
    }

    @Test
    fun newSignInBeginsFirstSyncBeforeTheStateSaysSignedIn() = runBlocking {
        dispatch { reply(200, authResult()) }
        onboarding.probe = { store.signedIn }

        store.login("ann", "secret-pass")

        assertEquals(false, onboarding.signedInAtBegin, "ожидание обмена — до публикации «вошёл»")
        assertTrue(store.signedIn)
    }

    @Test
    fun failedLoginNeverBeginsFirstSync() = runBlocking {
        dispatch { reply(401, errorBody("bad_credentials", "Неверный пароль")) }

        assertFailsWith<ApiError> { store.login("ann", "wrong") }

        assertTrue(onboarding.calls.isEmpty())
    }

    @Test
    fun logoutResetsOnboarding() = runBlocking {
        saveSession()
        store = newStore()
        subscribe()
        dispatch { reply(204) }

        store.logout()

        assertEquals(listOf("reset"), onboarding.calls)
    }

    @Test
    fun revokedSessionResetsOnboarding() = runBlocking {
        saveSession()
        store = newStore()

        vault.clearIfCurrent("tok-old") // ApiClient clears the revoked session before this callback.
        store.sessionEnded(ApiError(401, "unauthorized", "x"))

        assertEquals(listOf("reset"), onboarding.calls)
    }

    // --- сессия

    @Test
    fun unauthorizedOnMeSignsOutAndEmitsEvent() = runBlocking {
        saveSession()
        store = newStore().also { store = it }
        subscribe()
        dispatch { reply(401, errorBody("unauthorized", "Сессия закончилась")) }
        assertIs<AccountState.SignedIn>(store.state.value)

        assertFailsWith<ApiError> { store.refreshMe() }

        assertEquals(AccountState.SignedOut, store.state.value)
        assertNull(vault.token)
        assertNull(vault.userJson)
        assertEquals(listOf<SessionEvent>(SessionEvent.SignedOut(null)), events)
    }

    @Test
    fun banOnMeEndsSessionWithBanInfoAndEvent() = runBlocking {
        saveSession()
        store = newStore()
        subscribe()
        dispatch { reply(403, errorBody("account_banned", "banned", ""","until":2000000000000,"reason":"флуд"""")) }

        assertFailsWith<ApiError> { store.refreshMe() }

        val ban = BanInfo(2_000_000_000_000L, "флуд")
        assertEquals(AccountState.Banned(ban), store.state.value)
        assertEquals(listOf<SessionEvent>(SessionEvent.SignedOut(ban)), events)
        assertNull(vault.token)
    }

    @Test
    fun restoredSessionIsSignedInWithoutRequests() {
        saveSession()

        store = newStore()

        assertEquals("ann", (store.state.value as AccountState.SignedIn).user.login)
        assertTrue(store.signedIn)
        assertEquals(0, server.requestCount)
        assertTrue(onboarding.calls.isEmpty(), "восстановление с диска — не новый вход, обмен не ждём")
    }

    @Test
    fun tokenWithoutProfileIsSignedOut() {
        vault.save("tok-old", "не json")

        store = newStore()

        assertEquals(AccountState.SignedOut, store.state.value)
    }

    @Test
    fun startChecksServerRefreshesMeAndReportsDevice() = runBlocking {
        saveSession()
        store = newStore()
        subscribe()
        dispatch { request ->
            when (request.url.encodedPath) {
                "/api/health" -> reply(200, "{}")
                "/api/me" -> reply(200, """{"id":"u1","login":"ann","display_name":"Ann Updated"}""")
                else -> reply(200, """{"id":"d1","name":"Test phone","platform":"android","current":true}""")
            }
        }

        store.start()

        assertEquals(listOf("GET health", "GET me", "PUT me/device"), seen)
        assertEquals("Ann Updated", (store.state.value as AccountState.SignedIn).user.displayName)
        assertEquals("Ann Updated", vault.user(AccountUser.serializer())!!.displayName)
        assertEquals(listOf(true), events.map { (it as SessionEvent.SignedIn).restored })
        assertFalse(store.gateRequired.value)
    }

    @Test
    fun startWithServerDownKeepsRestoredProfile() = runBlocking {
        saveSession()
        store = newStore()
        subscribe()
        server.close()

        store.start()

        assertIs<AccountState.SignedIn>(store.state.value)
        assertEquals("tok-old", vault.token)
        assertFalse(store.reachable.value)
    }

    @Test
    fun logoutClearsVaultEvenWhenServerIsDown() = runBlocking {
        saveSession()
        store = newStore()
        subscribe()
        server.close()

        store.logout()

        assertEquals(AccountState.SignedOut, store.state.value)
        assertNull(vault.token)
        assertNull(vault.userJson)
        assertEquals(listOf<SessionEvent>(SessionEvent.SignedOut(null)), events)
    }

    @Test
    fun lateLogoutReplyCannotClearTheNewLogin() = runBlocking {
        saveSession()
        store = newStore()
        val left = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        dispatch { req ->
            if (req.url.encodedPath.endsWith("/logout")) {
                left.complete(Unit)
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                reply(204)
            } else reply(200, authResult("tok-new"))
        }
        val logout = async { store.logout() }
        try {
            withTimeout(5_000) { left.await() }
            store.login("ann", "password")
        } finally { release.countDown() }
        logout.await()
        assertIs<AccountState.SignedIn>(store.state.value)
        assertEquals("tok-new", vault.token)
    }

    @Test
    fun lateRevocationCallbackCannotClearNewLogin() = runBlocking {
        dispatch { reply(200, authResult("tok-new")) }
        store.login("ann", "password")
        store.sessionEnded(ApiError(401, "unauthorized", "expired"))
        assertIs<AccountState.SignedIn>(store.state.value)
        assertEquals("tok-new", vault.token)
    }

    @Test
    fun logoutAnsweredWith401EmitsOnlyOneEvent() = runBlocking {
        saveSession()
        store = newStore()
        subscribe()
        dispatch { reply(401, errorBody("unauthorized", "x")) }

        store.logout()

        assertEquals(1, events.size)
        assertNull(vault.token)
    }

    @Test
    fun deviceIdSurvivesLogout() = runBlocking {
        dispatch { reply(200, authResult()) }
        store.login("ann", "secret-pass")
        val id = vault.deviceId

        store.logout()

        assertEquals(id, vault.deviceId)
    }

    // --- ворота

    @Test
    fun gateRequiredWhenServerAliveAndNotSignedIn() = runBlocking {
        dispatch { reply(200, "{}") }
        assertFalse(store.gateRequired.value)

        store.checkServer()

        assertNull(store.healthHint.value)
        assertTrue(store.reachable.value)
        assertTrue(store.gateRequired.value)
    }

    @Test
    fun gateNotRequiredWhenServerDoesNotAnswer() = runBlocking {
        server.close()

        store.checkServer()

        assertEquals(ApiError.CONNECTION_HINT, store.healthHint.value)
        assertFalse(store.reachable.value)
        assertFalse(store.gateRequired.value)
        assertEquals(AccountState.SignedOut, store.state.value)
    }

    @Test
    fun health503AndRecoveryUpdateTheAccountHintWithoutSigningOut() = runBlocking {
        var status = 503
        dispatch { reply(status, "{}") }
        store.checkServer()
        assertEquals(ApiError.SERVER_RESPONSE_HINT, store.healthHint.value)
        status = 200
        store.checkServer()
        assertNull(store.healthHint.value)
        assertTrue(store.reachable.value)
    }

    @Test
    fun lateHealthErrorCannotReplaceNewerSuccess() = runBlocking {
        val arrived = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        dispatch {
            if (calls.getAndIncrement() == 0) {
                arrived.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                reply(503)
            } else reply(200, "{}")
        }
        val first = launch(Dispatchers.IO) { store.checkServer() }
        try {
            assertTrue(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
            store.checkServer()
        } finally { release.countDown() }
        first.join()
        assertTrue(store.reachable.value)
        assertNull(store.healthHint.value)
    }

    @Test
    fun gateNotRequiredInOfflineMode() = runBlocking {
        dispatch { reply(200, "{}") }
        OfflineFlag.set(true)

        store.checkServer()
        assertEquals(ApiError.OFFLINE_HINT, store.healthHint.value)

        assertFalse(store.gateRequired.value)
    }

    @Test
    fun gateOpensAfterLoginAndClosesAgainOnlyAfterLogoutWhenAlive() = runBlocking {
        dispatch { request -> if (request.url.encodedPath.endsWith("health")) reply(200, "{}") else reply(200, authResult()) }
        store.checkServer()
        assertTrue(store.gateRequired.value)

        store.login("ann", "secret-pass")
        assertFalse(store.gateRequired.value)

        store.logout()
        assertTrue(store.gateRequired.value)
    }

    @Test
    fun disabledServerMakesNoRequestsAndNoGate() = runBlocking {
        serverOn = false
        store.refreshEnabled()
        dispatch { reply(200, "{}") }

        store.checkServer()
        store.start()
        val error = assertFailsWith<ApiError> { store.login("ann", "secret-pass") }

        assertEquals(ApiError.SERVER_OFF_CODE, error.code)
        assertEquals(AccountState.ServerOff, store.state.value)
        assertFalse(store.gateRequired.value)
        assertEquals(0, server.requestCount)
    }

    // --- быстрая ссылка

    private fun link(expiresAt: Long = 100_000L) =
        AuthLink(code = "abc", url = "https://try-sonar.ru/auth/abc", expiresAt = expiresAt)

    @Test
    fun waitForLinkKeepsPollingOnPendingAndUnknownStatusThenSignsIn() = runBlocking {
        var polls = 0
        dispatch {
            when (++polls) {
                1 -> reply(200, """{"status":"pending"}""")
                2 -> reply(200, """{"status":"brand_new_status"}""")
                else -> reply(200, """{"status":"approved","session":"tok-link","user":$userJson}""")
            }
        }

        val status = store.waitForLink(link())

        assertEquals(AuthLinkPoll.Status.Approved, status)
        assertEquals("tok-link", vault.token)
        assertIs<AccountState.SignedIn>(store.state.value)
        assertEquals(3, polls)
        assertEquals(1, events.size)
    }

    @Test
    fun waitForLinkSurvivesTemporaryServerErrorButNotRefusal() = runBlocking {
        // сервер перезапускается или просит подождать — ссылка ещё живая, ждём дальше
        var polls = 0
        dispatch {
            when (++polls) {
                1 -> reply(502, "<html>Bad Gateway</html>")
                2 -> reply(503, """{"error":{"code":"unavailable","message":"Подожди"}}""")
                3 -> reply(429, """{"error":{"code":"rate_limited","message":"Подожди"}}""")
                4 -> reply(200, """{"status":"approved","session":"tok-link","user":$userJson}""")
                else -> reply(404, """{"error":{"code":"not_found","message":"Ссылка не найдена"}}""")
            }
        }

        assertEquals(AuthLinkPoll.Status.Approved, store.waitForLink(link()))
        assertEquals(4, polls)
        assertEquals(404, assertFailsWith<ApiError> { store.waitForLink(link()) }.status)
    }

    @Test
    fun waitForLinkReturnsRejectedAndExpired() = runBlocking {
        dispatch { reply(200, """{"status":"rejected"}""") }
        assertEquals(AuthLinkPoll.Status.Rejected, store.waitForLink(link()))

        nowMs = 200_000L
        assertEquals(AuthLinkPoll.Status.Expired, store.waitForLink(link(expiresAt = 100_000L)))
        assertNull(vault.token)
    }

    @Test
    fun waitForLinkApprovedWithoutSessionIsBadResponse() = runBlocking {
        dispatch { reply(200, """{"status":"approved"}""") }

        val error = assertFailsWith<ApiError> { store.waitForLink(link()) }

        assertEquals(ApiError.BAD_RESPONSE_CODE, error.code)
        assertNull(vault.token)
    }

    // --- подтверждение входа и устройства

    @Test
    fun handleAuthLinkOpensApprovalOnlyWhenSignedIn() = runBlocking {
        assertFalse(store.handleAuthLink("/abc/"))
        assertNull(store.pendingApproval.value)

        saveSession()
        store = newStore()
        assertTrue(store.handleAuthLink("/abc/"))
        assertEquals("abc", store.pendingApproval.value)

        dispatch { reply(204) }
        store.approve("abc")
        assertNull(store.pendingApproval.value)
        assertEquals(listOf("POST auth/link/abc/approve"), seen)
    }

    @Test
    fun revokingCurrentDeviceIsLogoutAndOtherDeviceIsRemoved() = runBlocking {
        saveSession()
        store = newStore()
        dispatch { request ->
            if (request.method == "GET") {
                reply(
                    200,
                    """[{"id":"d2","name":"PC","platform":"windows","created_at":1,"last_seen_at":5},
                       |{"id":"d1","name":"Me","platform":"android","created_at":1,"last_seen_at":1,"current":true}]""".trimMargin(),
                )
            } else {
                reply(204)
            }
        }
        store.loadDevices()
        assertEquals(listOf("d1", "d2"), store.devices.value.map { it.id })
        assertTrue(store.canRevokeOthers(nowMs = DeviceRules.REVOKE_DELAY_MS + 1))
        assertFalse(store.canRevokeOthers(nowMs = 2))

        store.revokeDevice("d2")
        assertEquals(listOf("d1"), store.devices.value.map { it.id })
        assertIs<AccountState.SignedIn>(store.state.value)

        store.revokeDevice("d1")
        assertEquals(AccountState.SignedOut, store.state.value)
        assertTrue(store.devices.value.isEmpty())
        assertNull(vault.token)
    }

    @Test
    fun changePasswordMarksProfileAsHavingPassword() = runBlocking {
        saveSession()
        store = newStore()
        var body: JsonObject? = null
        dispatch { request ->
            body = com.folzy.sonar.core.model.SonarJson.parseToJsonElement(request.body!!.utf8()).jsonObject
            reply(204)
        }

        store.changePassword(null, "new-secret-1")

        assertEquals(setOf("new_password"), body!!.keys)
        assertEquals(true, (store.state.value as AccountState.SignedIn).user.hasPassword)
        assertEquals(true, vault.user(AccountUser.serializer())!!.hasPassword)
        assertFailsWith<ApiError> { store.changePassword("old", "short") }
        assertEquals(JsonPrimitive("new-secret-1"), body!!["new_password"])
    }
}
