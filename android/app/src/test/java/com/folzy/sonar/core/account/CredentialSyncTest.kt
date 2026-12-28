package com.folzy.sonar.core.account

import com.folzy.sonar.core.account.CredentialSync.Local
import com.folzy.sonar.core.account.CredentialSync.Step
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.providers.CredentialCommit
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import com.folzy.sonar.core.storage.SecretStoreException
import java.io.IOException
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

class CredentialSyncTest {
    private class FakeHost(var local: Map<String, Local> = emptyMap(), override val supported: Set<String> = setOf("soundcloud", "yandex")) : CredentialHost {
        val applied = mutableListOf<Pair<String, Map<String, String>>>()
        val forgotten = mutableListOf<String>()
        var failApply = false
        var applyError: Exception = IllegalStateException("протух")
        var onApply: () -> Unit = {}
        val signal = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val changes: Flow<Unit> = signal

        var unread: Set<String> = emptySet()

        override suspend fun snapshot() = local

        override suspend fun hasRecord(service: String) = service in local || service in unread

        override suspend fun apply(service: String, fields: CredentialFields, commit: CredentialCommit) {
            onApply()
            if (failApply) throw applyError
            commit.run {
                applied += service to fields
                local = local + (service to Local(fields, "акк"))
            }
        }

        override fun forget(service: String) {
            forgotten += service
            local = local - service
        }
    }

    private val sc = mapOf("client_id" to "c".repeat(32), "oauth_token" to "tok")
    private val sc2 = mapOf("client_id" to "c".repeat(32), "oauth_token" to "tok-new")
    private val ym = mapOf("token" to "y0_abc")

    private lateinit var server: MockWebServer
    private lateinit var vault: SessionVault
    private val host = FakeHost()

    /** Что сервер отдаёт на `GET /services/credentials`. */
    @Volatile
    private var remoteJson = "{}"

    @Volatile
    private var getStatus = 200

    private val baseSerializer = MapSerializer(String.serializer(), String.serializer())

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "GET" -> MockResponse.Builder().code(getStatus).body(if (getStatus == 200) remoteJson else ERROR_BODY).build()
                else -> MockResponse.Builder().code(204).build()
            }
        }
        vault = SessionVault(InMemorySecretStore())
        vault.save("tok-1", """{"login":"a"}""")
    }

    @After
    fun stop() {
        OfflineFlag.set(false)
        server.close()
    }

    private fun api() = ApiClient(vault, baseUrl = { server.url("/api").toString() })

    private fun syncer(h: CredentialHost = host, journal: com.folzy.sonar.core.providers.Journal = CapturingJournal(), intervalMs: Long = 60_000, settleMs: Long = 10) =
        CredentialSyncer(h, api(), vault, journal, intervalMs = intervalMs, settleMs = settleMs)

    private class CapturingJournal : com.folzy.sonar.core.providers.Journal {
        val warnings = mutableListOf<String>()
        override fun note(text: String) = Unit
        override fun warn(text: String) {
            synchronized(warnings) { warnings += text }
        }
    }

    private fun remote(vararg entries: Pair<String, Map<String, String>>) {
        remoteJson = SonarJson.encodeToString(MapSerializer(String.serializer(), baseSerializer), mapOf(*entries))
    }

    private fun base(): Map<String, String> =
        vault.credBaseJson?.let { SonarJson.decodeFromString(baseSerializer, it) } ?: emptyMap()

    private fun setBase(vararg entries: Pair<String, Map<String, String>>) {
        vault.credBaseJson = SonarJson.encodeToString(baseSerializer, entries.associate { (svc, f) -> svc to CredentialSync.hash(f) })
    }

    // Обмен по HTTP

    @Test
    fun withoutSessionNoRequestIsMade() = runBlocking {
        vault.clear()
        host.local = mapOf("soundcloud" to Local(sc, "я"))

        assertFalse(syncer().run())

        assertEquals(0, server.requestCount)
    }

    @Test
    fun switchingAccountWhileReadingLocalSnapshotDoesNotStartANetworkRound() = runBlocking {
        val changingHost = object : CredentialHost by host {
            override suspend fun snapshot(): Map<String, Local> {
                vault.save("session-next", """{"login":"next"}""")
                return mapOf("yandex" to Local(ym, null))
            }
        }
        assertFalse(syncer(changingHost).run())
        assertEquals(0, server.requestCount)
        assertNull(vault.credBaseJson)
    }

    @Test
    fun delayedRemoteReadIsDiscardedBeforePutOrApplyingAnyProvider() = runBlocking {
        host.local = mapOf("yandex" to Local(ym, null)) // a normal round would push and apply
        remote("soundcloud" to sc)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                vault.save("session-next", """{"login":"next"}""")
                return MockResponse.Builder().code(200).body(remoteJson).build()
            }
        }
        assertFalse(syncer().run())
        assertEquals(1, server.requestCount)
        assertTrue(host.applied.isEmpty())
        assertTrue(host.forgotten.isEmpty())
        assertNull(vault.credBaseJson)
    }

    @Test
    fun tokenFromServerIsAppliedLocallyAndBaseIsStored() = runBlocking {
        remote("soundcloud" to sc)
        var notified = 0
        val syncer = CredentialSyncer(host, api(), vault, onServicesChanged = { notified++ })

        assertTrue(syncer.run())

        assertEquals(listOf("soundcloud" to sc), host.applied)
        assertEquals(1, server.requestCount, "только GET, без PUT")
        val get = server.takeRequest()
        assertEquals("/api/services/credentials", get.url.encodedPath)
        assertEquals("Bearer tok-1", get.headers["Authorization"])
        assertEquals(mapOf("soundcloud" to CredentialSync.hash(sc)), base())
        assertEquals(1, notified)
    }

    @Test
    fun localSignOutDeletesOnServer() = runBlocking {
        remote("soundcloud" to sc)
        val syncer = syncer()
        syncer.run()
        server.takeRequest()
        host.local = emptyMap() // вышли из SoundCloud на телефоне

        assertFalse(syncer.run())

        assertEquals("GET", server.takeRequest().method)
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/services/credentials", put.url.encodedPath)
        assertEquals("""{"soundcloud":null}""", put.body!!.utf8())
        assertTrue(base().isEmpty())
    }

    @Test
    fun unreadRecordIsNotDeletedOnServerButRealSignOutIs() = runBlocking {
        // запись о входе не прочиталась при запуске — это не «отключили здесь»: на других устройствах вход остаётся
        setBase("yandex" to ym)
        remote("yandex" to ym)
        host.unread = setOf("yandex")
        val syncer = syncer()

        assertFalse(syncer.run())
        assertEquals(1, server.requestCount) // только GET
        assertEquals(mapOf("yandex" to CredentialSync.hash(ym)), base())

        host.unread = emptySet()
        syncer.run()
        assertEquals(3, server.requestCount) // GET и PUT
        assertEquals(emptyMap<String, String>(), base())
    }

    @Test
    fun localSignInIsPushedWithAccountName() = runBlocking {
        host.local = mapOf("soundcloud" to Local(sc, "Вася"))

        assertFalse(syncer().run())

        server.takeRequest()
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals(
            """{"soundcloud":{"client_id":"${"c".repeat(32)}","oauth_token":"tok","name":"Вася"}}""",
            put.body!!.utf8(),
        )
        assertEquals(mapOf("soundcloud" to CredentialSync.hash(sc)), base())
    }

    @Test
    fun firstExchangeLocalWinsOverServer() = runBlocking {
        host.local = mapOf("soundcloud" to Local(sc2, null))
        remote("soundcloud" to sc, "yandex" to ym)

        syncer().run()

        assertEquals(listOf("yandex" to ym), host.applied, "чужой SoundCloud не применён, Яндекс взят с сервера")
        server.takeRequest()
        assertEquals("""{"soundcloud":{"client_id":"${"c".repeat(32)}","oauth_token":"tok-new"}}""", server.takeRequest().body!!.utf8())
        assertEquals(setOf("soundcloud", "yandex"), base().keys)
        assertEquals(CredentialSync.hash(sc2), base()["soundcloud"])
    }

    @Test
    fun serverChangeWithUntouchedLocalIsApplied() = runBlocking {
        host.local = mapOf("soundcloud" to Local(sc, null))
        setBase("soundcloud" to sc)
        remote("soundcloud" to sc2)

        assertTrue(syncer().run())

        assertEquals(listOf("soundcloud" to sc2), host.applied)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun signOutOnAnotherDeviceSignsOutHere() = runBlocking {
        host.local = mapOf("soundcloud" to Local(sc, null))
        setBase("soundcloud" to sc)
        remote()

        assertTrue(syncer().run())

        assertEquals(listOf("soundcloud"), host.forgotten)
        assertEquals(1, server.requestCount)
        assertTrue(base().isEmpty())
    }

    @Test
    fun servicesUnsupportedHereAreIgnored() = runBlocking {
        remote("youtube" to mapOf("cookie" to "c=1"), "spotify" to mapOf("sp_dc" to "x"), "vk" to mapOf("token" to "z"))

        assertFalse(syncer().run())

        assertTrue(host.applied.isEmpty())
        assertEquals(1, server.requestCount)
        assertTrue(base().isEmpty())
    }

    @Test
    fun failedApplyIsNotRetriedAndBaseDoesNotMove() = runBlocking {
        remote("yandex" to ym)
        host.failApply = true
        val journal = CapturingJournal()
        val syncer = syncer(journal = journal)

        assertFalse(syncer.run())
        assertFalse(syncer.run())

        assertTrue(host.applied.isEmpty())
        assertEquals(2, server.requestCount, "два GET, ни одного PUT")
        assertTrue(base().isEmpty(), "базы нет — «у меня отключили» не выведется")
        assertEquals(listOf("вход в yandex с другого устройства не прошёл"), journal.warnings.distinct())

        syncer.reset()
        host.failApply = false
        assertTrue(syncer.run())
        assertEquals(listOf("yandex" to ym), host.applied)
    }

    /** Ключ сменили на другом устройстве, а здесь в этот момент не было связи или сервис лежал. */
    @Test
    fun temporaryFailureKeepsTheNewerKeyAndTriesAgain() = runBlocking {
        val newer = mapOf("token" to "y0_new")
        val failures = listOf(
            IOException("timeout"), UnknownHostException(), ServiceError.http("Яндекс Музыка", 503), ServiceError.http("Яндекс Музыка", 429),
            ServiceError(SecretStoreException.MESSAGE), // ключ подошёл, но не записался на телефоне
        )
        for (error in failures) {
            host.applied.clear()
            host.local = mapOf("yandex" to Local(ym, "акк"))
            setBase("yandex" to ym)
            remote("yandex" to newer)
            host.failApply = true
            host.applyError = error
            val syncer = syncer()
            val before = server.requestCount

            assertFalse(syncer.run())
            host.failApply = false
            assertTrue(syncer.run(), "$error")

            assertEquals(listOf("yandex" to newer), host.applied)
            assertEquals(2, server.requestCount - before, "два GET, ни одного PUT: $error")
        }
    }

    @Test
    fun rejectedKeyIsNotTemporary() {
        for (error in listOf(ServiceError.http("SoundCloud", 401), ServiceError.http("SoundCloud", 403), ServiceError("Яндекс Музыка: токен не подошёл"))) {
            assertFalse(ServiceErrorText.isTemporary(error), "$error")
        }
    }

    @Test
    fun failedApplyWithoutLocalKeepsOldBase() = runBlocking {
        setBase("yandex" to ym)
        host.local = emptyMap()
        remote("yandex" to mapOf("token" to "y0_new"))
        host.failApply = true

        syncer().run()

        assertEquals(mapOf("yandex" to CredentialSync.hash(ym)), base())
    }

    @Test
    fun signOutDuringExchangeDoesNotWriteBase() = runBlocking {
        remote("soundcloud" to sc)
        host.onApply = { vault.clear() }

        assertFalse(syncer().run())
        assertTrue(host.applied.isEmpty())
        assertNull(vault.credBaseJson)
    }

    @Test
    fun serverErrorIsThrownAndBaseIsUntouched() = runBlocking {
        setBase("soundcloud" to sc)
        host.local = mapOf("soundcloud" to Local(sc, null))
        getStatus = 500

        val error = assertFailsWith<ApiError> { syncer().run() }

        assertEquals(500, error.status)
        assertEquals(mapOf("soundcloud" to CredentialSync.hash(sc)), base())
        assertTrue(host.forgotten.isEmpty())
    }

    @Test
    fun revokedSessionStopsExchange() = runBlocking {
        getStatus = 401

        assertFailsWith<ApiError> { syncer().run() }

        assertNull(vault.token)
    }

    // Цикл

    @Test
    fun loopRunsAtStartOnLocalChangeAndOnSignIn() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val syncer = syncer()
        syncer.start(scope)
        awaitRequests(1)

        host.signal.emit(Unit)
        awaitRequests(2)

        syncer.onSignedIn()
        awaitRequests(3)

        syncer.stop()
        delay(150)
        host.signal.emit(Unit)
        delay(150)
        assertEquals(3, server.requestCount, "после stop обменов нет")
        scope.cancel()
    }

    @Test
    fun roundDoneIsReportedAfterEveryLoopRoundEvenWhenServerFails() = runBlocking {
        getStatus = 500
        val rounds = java.util.concurrent.atomic.AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val syncer = CredentialSyncer(host, api(), vault, intervalMs = 30, onRoundDone = { rounds.incrementAndGet() })
        syncer.start(scope)

        withTimeout(5_000) { while (rounds.get() < 2) delay(10) }
        syncer.stop()
        scope.cancel()
    }

    @Test
    fun loopDoesNothingWithoutSession() = runBlocking {
        vault.clear()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val syncer = syncer(intervalMs = 30)
        syncer.start(scope)

        delay(200)
        syncer.stop()

        assertEquals(0, server.requestCount)
        scope.cancel()
    }

    @Test
    fun supersededProviderConnectionDoesNotStopBackgroundExchange() = runBlocking {
        remote("soundcloud" to sc)
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val applied = CompletableDeferred<Unit>()
        val changingHost = object : CredentialHost by host {
            override suspend fun apply(service: String, fields: CredentialFields, commit: CredentialCommit) {
                if (attempts.incrementAndGet() == 1) throw CancellationException()
                host.apply(service, fields, commit)
                applied.complete(Unit)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val syncer = syncer(h = changingHost, intervalMs = 30)
        try {
            syncer.start(scope)
            withTimeout(5_000) { applied.await() }
            assertEquals(listOf("soundcloud" to sc), host.applied)
            assertEquals("tok-1", vault.token)
        } finally {
            syncer.stop()
            scope.cancel()
        }
    }

    @Test
    fun credentialDiagnosticsDoNotEchoErrorFieldsFromTheServer() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder()
                .code(503).body("""{"error":{"code":"synthetic-private-value","message":"synthetic-private-detail"}}""").build()
        }
        val reported = CompletableDeferred<String>()
        val journal = object : com.folzy.sonar.core.providers.Journal {
            override fun note(text: String) = Unit
            override fun warn(text: String) { reported.complete(text) }
        }
        val syncer = syncer(journal = journal)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            syncer.start(scope)
            assertEquals("обмен входами в сервисы не прошёл: http_503", withTimeout(5_000) { reported.await() })
        } finally {
            syncer.stop()
            scope.cancel()
        }
    }

    @Test
    fun loopSurvivesServerErrors() = runBlocking {
        getStatus = 500
        val journal = CapturingJournal()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val syncer = syncer(journal = journal, intervalMs = 30)
        syncer.start(scope)

        awaitRequests(3)
        syncer.stop()

        assertTrue(journal.warnings.isNotEmpty() && journal.warnings.all { it == "обмен входами в сервисы не прошёл: http_500" }, journal.warnings.toString())
        scope.cancel()
    }

    private suspend fun awaitRequests(count: Int) {
        withTimeout(5_000) { while (server.requestCount < count) delay(10) }
    }

    // Чистые правила слияния

    private fun fields(value: String) = mapOf("token" to value)

    @Test
    fun planCoversEveryCombination() {
        val a = fields("a")
        val b = fields("b")
        fun plan(local: Map<String, String>?, remote: Map<String, String>?, was: Map<String, String>?) = CredentialSync.plan(
            local = listOfNotNull(local?.let { "s" to it }).toMap(),
            remote = listOfNotNull(remote?.let { "s" to it }).toMap(),
            base = was?.let { mapOf("s" to CredentialSync.hash(it)) } ?: emptyMap(),
        )

        assertEquals(emptyList(), plan(a, a, null), "одно и то же")
        assertEquals(emptyList(), plan(a, a, b))
        assertEquals(listOf(Step.Apply("s")), plan(a, b, a), "поменял сервер")
        assertEquals(listOf(Step.Push("s")), plan(a, b, b), "поменял я")
        assertEquals(listOf(Step.Push("s")), plan(a, b, null), "первый обмен — своё")
        assertEquals(listOf(Step.Forget("s")), plan(a, null, a), "отключили на другом")
        assertEquals(listOf(Step.Push("s")), plan(a, null, null))
        assertEquals(listOf(Step.Push("s")), plan(a, null, b))
        assertEquals(listOf(Step.Delete("s")), plan(null, a, a), "отключили здесь")
        assertEquals(listOf(Step.Apply("s")), plan(null, a, null))
        assertEquals(listOf(Step.Apply("s")), plan(null, a, b))
        assertEquals(emptyList(), plan(null, null, a))
    }

    @Test
    fun nextBaseFollowsWhatIsNowOnServer() {
        val local = mapOf("soundcloud" to sc, "yandex" to ym)
        val remote = mapOf("soundcloud" to sc2)
        val steps = listOf(Step.Push("soundcloud"), Step.Push("yandex"))

        val next = CredentialSync.nextBase(local, remote, emptyMap(), steps, emptySet())

        assertEquals(mapOf("soundcloud" to CredentialSync.hash(sc), "yandex" to CredentialSync.hash(ym)), next)
        assertEquals(emptyMap(), CredentialSync.nextBase(emptyMap(), remote, emptyMap(), listOf(Step.Delete("soundcloud")), emptySet()))
        assertEquals(
            mapOf("soundcloud" to CredentialSync.hash(sc2)),
            CredentialSync.nextBase(emptyMap(), remote, emptyMap(), emptyList(), emptySet()),
            "без шага — как на сервере",
        )
    }

    @Test
    fun hashIgnoresOrderAndSeesValues() {
        assertEquals(
            CredentialSync.hash(linkedMapOf("a" to "1", "b" to "2")),
            CredentialSync.hash(linkedMapOf("b" to "2", "a" to "1")),
        )
        assertNotEquals(CredentialSync.hash(mapOf("a" to "1")), CredentialSync.hash(mapOf("a" to "2")))
        assertEquals(64, CredentialSync.hash(emptyMap()).length)
    }

    @Test
    fun cleanTrimsAndDropsEmpty() {
        assertEquals(
            mapOf("client_id" to "abc"),
            CredentialSync.clean(mapOf("client_id" to " abc\n", "oauth_token" to "  ", "x" to null)),
        )
    }

    @Test
    fun knownDropsUnknownServices() {
        assertEquals(setOf("yandex"), CredentialSync.known(mapOf("yandex" to ym, "vk" to ym)).keys)
    }

    private companion object {
        const val ERROR_BODY = """{"error":{"code":"http_500","message":"Сервер Sonar сейчас недоступен"}}"""
    }
}
