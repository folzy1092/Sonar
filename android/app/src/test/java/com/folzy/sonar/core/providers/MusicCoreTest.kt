package com.folzy.sonar.core.providers

import com.folzy.sonar.core.importer.CATALOG_EXTERNAL
import com.folzy.sonar.core.importer.CATALOG_GUIDE
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import com.folzy.sonar.core.storage.SecretStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Фасад сервисов без настоящей сети: SoundCloud и Яндекс — на MockWebServer, часы и тихий вход — подставные.
 * Те же случаи, что у `MusicCore.swift` и `SoundCloudRepairTests.swift`: ключи в хранилище, `Status`, починка 401, кэши, ссылки.
 */
class MusicCoreTest {
    private class Hit(val path: String, val query: HttpUrl, val clientId: String?, val auth: String?)

    private lateinit var server: MockWebServer
    private val hits = CopyOnWriteArrayList<Hit>()

    @Volatile
    private var handler: (Hit) -> MockResponse = { reply(404, "{}") }

    private val secrets = InMemorySecretStore()
    private var now = 1_700_000_000_000L
    private val oldId = "o".repeat(32)
    private val newId = "n".repeat(32)

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val hit = Hit(
                        path = request.url.encodedPath,
                        query = request.url,
                        clientId = request.url.queryParameter("client_id"),
                        auth = request.headers["Authorization"],
                    )
                    hits += hit
                    return handler(hit)
                }
            }
            start()
        }
    }

    @After
    fun stop() {
        OfflineFlag.set(false)
        server.close()
    }

    // Вспомогательное

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private fun ok(body: String) = reply(200, body)

    private fun count(path: String) = hits.count { it.path == path }

    private fun base(path: String) = server.url(path).toString().trimEnd('/')

    private fun clients(
        publicId: suspend () -> String = { newId },
        landed: suspend (String) -> String = { it },
    ) = ServiceClients(
        soundCloud = { SoundCloud(it.clientId, it.oauthToken, apiBase = base("/v2")) },
        yandex = { Yandex(it, baseUrl = base("/ym")) },
        youtube = { YouTube(it, apiBase = base("/yt"), playerUrl = base("/ytp")) },
        youTubeVisitor = { "VISITOR" },
        publicClientId = publicId,
        landedUrl = landed,
    )

    private fun core(
        clients: ServiceClients = clients(),
        serverCreds: suspend () -> SoundCloudCreds? = { null },
    ) = MusicCore(secrets, clients, serverCreds, clockMs = { now }, ioDispatcher = Dispatchers.Unconfined)

    private fun seedSoundCloud(creds: SoundCloudCreds, account: ServiceAccount = ServiceAccount(name = "Ян", uid = "42")) {
        secrets.put(
            "service.soundcloud",
            SonarJson.encodeToString(StoredService.serializer(SoundCloudCreds.serializer()), StoredService(creds, account)),
        )
    }

    private fun seedYandex(token: String = "y0_tok", account: ServiceAccount = ServiceAccount(name = "Ян", uid = "7")) {
        secrets.put(
            "service.yandex",
            SonarJson.encodeToString(StoredService.serializer(YandexCreds.serializer()), StoredService(YandexCreds(token), account)),
        )
    }

    private fun storedSoundCloud(): StoredService<SoundCloudCreds> =
        SonarJson.decodeFromString(
            StoredService.serializer(SoundCloudCreds.serializer()),
            assertNotNull(secrets.get("service.soundcloud")),
        )

    private fun scTrack(id: Long, plays: Int = 0, policy: String = "ALLOW") =
        """{"id": $id, "title": "T$id", "policy": "$policy", "sharing": "public", "streamable": true, "playback_count": $plays, "track_authorization": "auth",
            "user": {"id": 5, "username": "U"},
            "media": {"transcodings": [{"url": "${base("/v2/media/$id")}", "preset": "aac_160k", "snipped": ${policy == "SNIP"},
              "format": {"protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\""}}]}}"""

    private fun collection(vararg items: String) = """{"collection": [${items.joinToString(",")}]}"""

    private val me = """{"id": 42, "username": "Ян", "avatar_url": "https://a/x.jpg"}"""

    private val yandexAccount = """{"result": {"account": {"uid": 7, "displayName": "Ян"}, "plus": {"hasPlus": true}}}"""

    // Ключи: сохранение, чтение, выход

    @Test
    fun staleSoundCloudSyncCannotInstallAnAlreadyValidatedAccount() = runBlocking<Unit> {
        handler = { ok(me) }
        val core = core()
        val guard = CredentialCommit { throw java.util.concurrent.CancellationException("Account changed") }
        assertFailsWith<java.util.concurrent.CancellationException> { core.connectSoundCloud(SoundCloudCreds(oldId, "tok"), guard) }
        assertNull(secrets.get("service.soundcloud"))
        assertNull(core.status.value.soundCloud)
    }

    @Test
    fun staleYandexSyncCannotInstallAnAlreadyValidatedAccount() = runBlocking<Unit> {
        handler = { ok(yandexAccount) }
        val core = core()
        val guard = CredentialCommit { throw java.util.concurrent.CancellationException("Account changed") }
        assertFailsWith<java.util.concurrent.CancellationException> { core.connectYandex("y0_test", guard) }
        assertNull(secrets.get("service.yandex"))
        assertNull(core.status.value.yandex)
    }

    @Test
    fun connectSoundCloudSavesKeysAndSurvivesRestart() = runBlocking<Unit> {
        handler = { ok(me) }
        val first = core()
        val account = first.connectSoundCloud(SoundCloudCreds(oldId, "tok"))
        assertEquals("42", account.uid)
        assertEquals(account, first.status.value.soundCloud)
        assertEquals(SoundCloudCreds(oldId, "tok"), storedSoundCloud().creds)

        val restarted = core()
        assertEquals(account, restarted.status.value.soundCloud)
        assertEquals("tok", restarted.soundCloudToken())
        assertNull(restarted.status.value.yandex)
    }

    @Test
    fun connectSoundCloudTrimsAndDropsEmptyToken() = runBlocking<Unit> {
        handler = { ok(collection()) }
        val core = core()
        core.connectSoundCloud(SoundCloudCreds("  $oldId \n", "   "))
        assertEquals(SoundCloudCreds(oldId, null), storedSoundCloud().creds)
        assertEquals("/v2/search/tracks", hits.single().path)
        assertNull(hits.single().auth)
    }

    @Test
    fun shortClientIdIsRejectedWithoutRequest() = runBlocking<Unit> {
        val core = core()
        assertFailsWith<ServiceError> { core.connectSoundCloud(SoundCloudCreds("short", "tok")) }
        assertTrue(hits.isEmpty())
        assertNull(secrets.get("service.soundcloud"))
        assertNull(core.status.value.soundCloud)
    }

    @Test
    fun rejectedKeysAreNotSaved() = runBlocking<Unit> {
        handler = { reply(401, "{}") }
        val core = core()
        val error = assertFailsWith<ServiceError> { core.connectSoundCloud(SoundCloudCreds(oldId, "tok")) }
        assertTrue(error.message.contains("HTTP 401"))
        assertNull(secrets.get("service.soundcloud"))
        assertNull(core.status.value.soundCloud)
    }

    @Test
    fun connectYandexSavesTokenAndStatus() = runBlocking<Unit> {
        handler = { ok(yandexAccount) }
        val core = core()
        val account = core.connectYandex("  y0_tok ")
        assertEquals("7", account.uid)
        assertEquals(true, account.premium)
        assertEquals("OAuth y0_tok", hits.single().auth)
        assertEquals(account, core.status.value.yandex)
        assertTrue(core.hasYandex)
        assertTrue(core().hasYandex)
        assertFailsWith<ServiceError> { core.connectYandex("   ") }
    }

    @Test
    fun yandexLatestStartedLoginWinsEvenWhenOlderValidationCompletesFirst() = runBlocking<Unit> {
        seedYandex("y0_current", ServiceAccount(uid = "50"))
        val firstEntered = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val firstRelease = CountDownLatch(1)
        val secondRelease = CountDownLatch(1)
        handler = { hit ->
            when (hit.auth) {
                "OAuth y0_old" -> {
                    firstEntered.complete(Unit)
                    check(firstRelease.await(5, TimeUnit.SECONDS))
                    ok(yandexAccount.replace("\"uid\": 7", "\"uid\": 51"))
                }
                "OAuth y0_new" -> {
                    secondEntered.complete(Unit)
                    check(secondRelease.await(5, TimeUnit.SECONDS))
                    ok(yandexAccount.replace("\"uid\": 7", "\"uid\": 52"))
                }
                else -> reply(401, "{}")
            }
        }
        val core = core()
        val old = async { core.connectYandex("y0_old") }
        try {
            withTimeout(5_000) { firstEntered.await() }
            val newest = async { core.connectYandex("y0_new") }
            withTimeout(5_000) { secondEntered.await() }
            firstRelease.countDown()
            assertFailsWith<CancellationException> { old.await() }
            assertEquals("50", core.status.value.yandex?.uid)
            assertEquals("y0_current", core.credentialSnapshot()[Service.Yandex]?.fields?.get("token"))
            secondRelease.countDown()
            assertEquals("52", newest.await().uid)
            assertEquals("52", core.status.value.yandex?.uid)
            assertEquals("y0_new", core.credentialSnapshot()[Service.Yandex]?.fields?.get("token"))
        } finally { firstRelease.countDown(); secondRelease.countDown() }
    }

    @Test
    fun disconnectWhileYandexValidatesCannotReinstallOldCredentials() = runBlocking<Unit> {
        seedYandex()
        val seen = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        handler = { seen.complete(Unit); check(release.await(5, TimeUnit.SECONDS)); ok(yandexAccount) }
        val core = core()
        val pending = async { core.connectYandex("y0_delayed") }
        try {
            withTimeout(5_000) { seen.await() }
            core.disconnect(Service.Yandex)
            release.countDown()
            assertFailsWith<CancellationException> { pending.await() }
            assertNull(core.status.value.yandex)
            assertNull(secrets.get("service.yandex"))
        } finally { release.countDown() }
    }

    @Test
    fun oldYandexStreamCannotBeReturnedOrRepopulateCacheAfterReconnect() = runBlocking<Unit> {
        seedYandex("y0_old")
        val seen = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        handler = { hit -> when (hit.path) {
            "/ym/account/status" -> ok(yandexAccount.replace("\"uid\": 7", "\"uid\": 8"))
            "/ym/get-file-info" -> if (hit.auth == "OAuth y0_old") {
                seen.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                ok("""{"result":{"downloadInfo":{"codec":"flac-mp4","transport":"raw","url":"https://cdn.invalid/old"}}}""")
            } else ok("""{"result":{"downloadInfo":{"codec":"flac-mp4","transport":"raw","url":"https://cdn.invalid/new"}}}""")
            else -> reply(404, "{}")
        } }
        val core = core()
        core.ready()
        val previousGeneration = core.currentYandexGeneration()
        val stale = async { core.stream("ym:5") }
        try {
            withTimeout(5_000) { seen.await() }
            core.disconnect(Service.Yandex)
            core.connectYandex("y0_new")
            val expected = StreamSource.File("https://cdn.invalid/new", "FLAC")
            assertEquals(expected, core.stream("ym:5"))
            assertFailsWith<CancellationException> { core.stream("ym:5", expectedYandexGeneration = previousGeneration) }
            release.countDown()
            assertFailsWith<CancellationException> { stale.await() }
            assertEquals(expected, core.stream("ym:5"))
            assertEquals(1, hits.count { it.path == "/ym/get-file-info" && it.auth == "OAuth y0_new" })
            core.disconnect(Service.Yandex)
            assertFailsWith<ServiceError> { core.stream("ym:5") }
            assertEquals(2, count("/ym/get-file-info"))
        } finally { release.countDown() }
    }

    @Test
    fun lateYandexSearchAndAliasesAreNotPublishedUnderNewProviderAccount() = runBlocking<Unit> {
        seedYandex("y0_old")
        val seen = CompletableDeferred<Unit>()
        val requestCount = AtomicInteger()
        val release = CountDownLatch(1)
        fun result(id: Int) = """{"result":{"tracks":{"results":[{"id":$id,"title":"Song","artists":[{"id":3,"name":"Artist"}],"durationMs":180000}]}}}"""
        handler = { hit -> when (hit.path) {
            "/ym/account/status" -> ok(yandexAccount.replace("\"uid\": 7", "\"uid\": 8"))
            "/ym/search" -> if (hit.auth == "OAuth y0_old") {
                if (requestCount.incrementAndGet() == 2) seen.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS)); ok(result(11))
            } else ok(result(22))
            else -> reply(404, "{}")
        } }
        val core = core()
        core.ready()
        val state = core.fallbackState
        state.remember("sc:1", ServiceID.Ym, "ym:11")
        state.remember("sc:2", ServiceID.Ym, null)
        state.remember("ym:11", ServiceID.Sc, "sc:1")
        state.remember("sc:1", ServiceID.Yt, "yt:3")
        state.setRoute("sc:1", FallbackVia("ym:11", ServiceID.Ym, ServiceID.Sc, FallbackReason.Preferred))
        val wanted = TrackMatch.from(Track("sc:99", "Song", "Artist", durationMs = 180000))
        val search = async { core.search("Artist Song", Service.Yandex) }
        val alias = async { core.aliasRef("sc:99", wanted, ServiceID.Ym) }
        try {
            withTimeout(5_000) { seen.await() }
            core.connectYandex("y0_new")
            assertNull(state.known("sc:1", ServiceID.Ym))
            assertNull(state.known("sc:2", ServiceID.Ym))
            assertNull(state.known("ym:11", ServiceID.Sc))
            assertNull(state.route("sc:1"))
            assertEquals("yt:3", state.known("sc:1", ServiceID.Yt)?.ref)
            release.countDown()
            assertFailsWith<CancellationException> { search.await() }
            assertFailsWith<CancellationException> { alias.await() }
            assertNull(state.known("sc:99", ServiceID.Ym))
            assertEquals("ym:22", core.aliasRef("sc:99", wanted, ServiceID.Ym))
            assertEquals("ym:22", state.known("sc:99", ServiceID.Ym)?.ref)
            assertEquals(listOf("ym:22"), core.search("Artist Song", Service.Yandex).map { it.ref })
        } finally { release.countDown() }
    }

    @Test
    fun reconnectWithIdenticalAccountMetadataStillAdvancesVisibleSession() = runBlocking<Unit> {
        seedYandex("y0_old", ServiceAccount(name = "Ян", uid = "7", premium = true))
        handler = { ok(yandexAccount) }
        val core = core()
        core.ready()
        val old = core.status.value
        assertNotNull(old.yandexSession)
        core.connectYandex("y0_new")
        val fresh = core.status.value
        assertEquals(old.yandex, fresh.yandex)
        assertNotEquals(old.yandexSession, fresh.yandexSession)
        core.disconnect(Service.Yandex)
        assertNull(core.status.value.yandexSession)
    }

    @Test
    fun myPlaylistsDoesNotReturnPrivateYandexAlbumFromEarlierAccountAfterAnotherProviderWait() = runBlocking<Unit> {
        seedYandex("y0_old")
        secrets.put("service.youtube", SonarJson.encodeToString(StoredService.serializer(YouTubeCreds.serializer()),
            StoredService(YouTubeCreds("SAPISID=synthetic"), ServiceAccount(name = "YT"))))
        val laterProvider = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        handler = { hit -> when (hit.path) {
            "/ym/users/7/playlists/list" -> ok("""{"result":[{"uid":7,"kind":5,"title":"Old private list"}]}""")
            "/yt/browse" -> {
                laterProvider.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS)); ok("{}")
            }
            "/ym/account/status" -> ok(yandexAccount.replace("\"uid\": 7", "\"uid\": 8"))
            else -> reply(404, "{}")
        } }
        val core = core()
        val stale = async { core.myPlaylists() }
        try {
            withTimeout(5_000) { laterProvider.await() }
            assertEquals(1, count("/ym/users/7/playlists/list"))
            core.connectYandex("y0_new")
            release.countDown()
            assertFailsWith<CancellationException> { stale.await() }
        } finally { release.countDown() }
    }

    @Test
    fun oldYandexLikesCannotBeReturnedAfterChangingAccount() = runBlocking<Unit> {
        seedYandex("y0_old")
        val seen = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        handler = { hit -> when (hit.path) {
            "/ym/account/status" -> ok(yandexAccount.replace("\"uid\": 7", "\"uid\": 8"))
            "/ym/users/7/likes/tracks" -> {
                check(hit.auth == "OAuth y0_old")
                seen.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS)); ok("""{"result":{"library":{"tracks":[]}}}""")
            }
            "/ym/users/8/likes/tracks" -> {
                check(hit.auth == "OAuth y0_new")
                ok("""{"result":{"library":{"tracks":[]}}}""")
            }
            else -> reply(404, "{}")
        } }
        val core = core()
        val stale = async { core.playlist("ympl:likes") }
        try {
            withTimeout(5_000) { seen.await() }
            core.connectYandex("y0_new")
            val current = core.playlist("ympl:likes")
            assertEquals(0, current.tracks.size)
            release.countDown()
            assertFailsWith<CancellationException> { stale.await() }
            assertEquals(1, count("/ym/users/7/likes/tracks"))
            assertEquals(1, count("/ym/users/8/likes/tracks"))
        } finally { release.countDown() }
    }

    @Test
    fun disconnectErasesStoredKeysAndUpdatesStatus() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        seedYandex()
        val core = core()
        assertNotNull(core.status.value.soundCloud)
        assertNotNull(core.status.value.yandex)

        core.disconnect(Service.Soundcloud)
        assertNull(secrets.get("service.soundcloud"))
        assertNull(core.status.value.soundCloud)
        assertNotNull(core.status.value.yandex)
        assertNull(core().status.value.soundCloud)

        core.disconnect(Service.Yandex)
        assertNull(secrets.get("service.yandex"))
        assertFalse(core.hasYandex)
        assertEquals(MusicCore.Status(), core.status.value)
    }

    @Test
    fun brokenStoredValueIsTreatedAsNotConnected() {
        secrets.put("service.soundcloud", "не json")
        assertNull(core().status.value.soundCloud)
    }

    @Test
    fun configureKeepsSoundCloudViaYandexFlag() {
        val core = core()
        assertFalse(core.soundCloudViaYandex)
        core.configure(soundCloudViaYandex = true)
        assertTrue(core.soundCloudViaYandex)
    }

    // Поиск

    @Test
    fun soundCloudSearchUsesPublicClientIdAndNeverAsksYandex() = runBlocking<Unit> {
        handler = { ok(collection(scTrack(1))) }
        val found = core(clients(publicId = { newId })).search("q", Service.Soundcloud)
        assertEquals(listOf("sc:1"), found.map { it.ref })
        val hit = hits.single()
        assertEquals(newId, hit.clientId)
        assertNull(hit.auth)
        assertTrue(hits.none { it.path.startsWith("/ym") })
    }

    @Test
    fun personalSoundCloudSearchSendsToken() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { ok(collection(scTrack(1))) }
        core().withSoundCloud { it.search("q", 30) }
        assertEquals(oldId, hits.single().clientId)
        assertEquals("OAuth tok", hits.single().auth)
    }

    @Test
    fun yandexSearchWithoutConnectionFailsWithoutRequests() = runBlocking<Unit> {
        val error = assertFailsWith<ServiceError> { core().search("q", Service.Yandex) }
        assertEquals("Яндекс Музыка не подключена — открой Профиль → Сервисы", error.message)
        assertTrue(hits.isEmpty())
        assertFailsWith<ServiceError> { core().searchMore("q", Service.Yandex) }
        assertTrue(hits.isEmpty())
    }

    @Test
    fun yandexSearchAsksOnlyYandex() = runBlocking<Unit> {
        seedYandex()
        handler = {
            ok("""{"result": {"tracks": {"results": [{"id": 1, "title": "T", "artists": [{"id": 2, "name": "N"}]}]}}}""")
        }
        val found = core().search("q", Service.Yandex)
        assertEquals(listOf("ym:1"), found.map { it.ref })
        assertTrue(hits.all { it.path.startsWith("/ym") })
    }

    @Test
    fun soundCloudSearchMoreCollectsThreeTabs() = runBlocking<Unit> {
        handler = { hit ->
            when (hit.path) {
                "/v2/search/users" -> ok(collection("""{"id": 1, "username": "A"}"""))
                "/v2/search/albums" -> ok(collection("""{"id": 2, "title": "Al", "set_type": "album", "user": {"id": 1, "username": "A"}}"""))
                "/v2/search/playlists_without_albums" -> ok(collection("""{"id": 3, "title": "P", "user": {"username": "A"}}"""))
                else -> reply(404, "{}")
            }
        }
        val more = core().searchMore("q", Service.Soundcloud)
        assertEquals(listOf("sca:1"), more.artists.map { it.ref })
        assertEquals(listOf("scalb:2"), more.albums.map { it.ref })
        assertEquals(listOf("scpl:3"), more.playlists.map { it.ref })
    }

    @Test
    fun spotifyWithoutConnectionAsksToConnect() = runBlocking<Unit> {
        val core = core()
        val id = "4cOdK2wGLETKBW3PvgPWqT"
        assertEquals(Spotify.NOT_CONNECTED, assertFailsWith<ServiceError> { core.album("spalb:$id") }.message)
        assertEquals(Spotify.NOT_CONNECTED, assertFailsWith<ServiceError> { core.playlist("sppl:$id") }.message)
        assertEquals(Spotify.NOT_CONNECTED, assertFailsWith<ServiceError> { core.artist("spa:$id") }.message)
        assertTrue(hits.isEmpty())
    }

    // Починка 401

    @Test
    fun guestRequestsShareInitialLookupAndRenewalAfterConcurrent401s() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "personal"))
        val asked = AtomicInteger()
        val first = AtomicInteger()
        val waiting = kotlinx.coroutines.CompletableDeferred<Unit>()
        val core = core(clients(publicId = {
            delay(10)
            if (asked.getAndIncrement() == 0) oldId else newId
        }))
        val results = (1..8).map {
            async {
                var attempts = 0
                core.withPublicSoundCloud { sc ->
                    attempts++
                    if (sc.clientId == oldId) {
                        if (first.incrementAndGet() == 8) waiting.complete(Unit)
                        withTimeout(5000) { waiting.await() }
                        throw ServiceError("SoundCloud: HTTP 401")
                    }
                    sc.clientId to attempts
                }
            }
        }.map { it.await() }
        assertEquals(List(8) { newId to 2 }, results)
        assertEquals(2, asked.get())
        assertEquals("personal", core.soundCloudToken())
    }

    @Test
    fun guestDoesNotRepeatRejectedIdOrRefreshAgainImmediately() = runBlocking<Unit> {
        val asked = AtomicInteger()
        val core = core(clients(publicId = { asked.incrementAndGet(); oldId }))
        var attempts = 0
        repeat(3) {
            assertFailsWith<ServiceError> {
                core.withPublicSoundCloud<Unit> {
                    attempts++
                    throw ServiceError("SoundCloud: HTTP 401")
                }
            }
        }
        assertEquals(3, attempts)
        assertEquals(2, asked.get())
    }

    @Test
    fun publicClientId401IsRenewed() = runBlocking<Unit> {
        val asked = AtomicInteger()
        handler = { hit -> if (hit.clientId == oldId) reply(401, "{}") else ok(collection(scTrack(1))) }
        val core = core(clients(publicId = { if (asked.getAndIncrement() == 0) oldId else newId }))
        assertEquals(1, core.search("q", Service.Soundcloud).size)
        assertEquals(2, asked.get())
        assertEquals(listOf(oldId, newId), hits.map { it.clientId })
    }

    @Test
    fun ownKeys401TakesNewClientIdAndSavesIt() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit -> if (hit.clientId == newId) ok(if (hit.path == "/v2/me") me else collection(scTrack(1))) else reply(401, "{}") }
        val core = core(clients(publicId = { newId }))
        assertEquals(1, core.withSoundCloud { it.search("q", 30) }.size)
        assertEquals(SoundCloudCreds(newId, "tok"), storedSoundCloud().creds)
        assertEquals(42.toString(), storedSoundCloud().account.uid)
        assertEquals("tok", core.soundCloudToken())
    }

    @Test
    fun ownKeys401FallsBackToSilentLogin() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit -> if (hit.auth == "OAuth fresh") ok(if (hit.path == "/v2/me") me else collection(scTrack(1))) else reply(401, "{}") }
        val asked = CopyOnWriteArrayList<String?>()
        val core = core(clients(publicId = { oldId }))
        core.setSoundCloudRelogin({ old -> asked += old; SoundCloudRepair.Silent.Fresh("fresh") }, { true })
        assertEquals(1, core.withSoundCloud { it.search("q", 30) }.size)
        assertEquals(listOf<String?>("tok"), asked)
        assertEquals(SoundCloudCreds(oldId, "fresh"), storedSoundCloud().creds)
        assertEquals("fresh", core.soundCloudToken())
    }

    @Test
    fun ownKeys401TakesLoginFromServer() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit -> if (hit.auth == "OAuth remote") ok(if (hit.path == "/v2/me") me else collection(scTrack(1))) else reply(401, "{}") }
        val core = core(clients(publicId = { oldId }), serverCreds = { SoundCloudCreds(oldId, "remote") })
        assertEquals(1, core.withSoundCloud { it.search("q", 30) }.size)
        assertEquals("remote", core.soundCloudToken())
    }

    @Test
    fun confirmedAccountRefusalShowsBannerWithoutRepeat() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { reply(401, "{}") }
        val asked = AtomicInteger()
        val core = core(clients(publicId = { oldId }))
        core.setSoundCloudRelogin({ asked.incrementAndGet(); SoundCloudRepair.Silent.Same }, { true })
        val banner = async(start = CoroutineStart.UNDISPATCHED) { core.reloginNeeded.first() }
        val first = assertFailsWith<ServiceError> { core.withSoundCloud { it.search("q", 30) } }
        assertEquals(SoundCloudRepair.RELOGIN_MESSAGE, first.message)
        withTimeout(5_000) { banner.await() }
        val count = hits.size
        assertFailsWith<ServiceError> { core.withSoundCloud { it.search("q", 30) } }
        assertEquals(count, hits.size)
        assertEquals(1, asked.get())
    }

    @Test
    fun reconnectingClearsStaleState() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { reply(401, "{}") }
        val core = core(clients(publicId = { oldId }))
        core.setSoundCloudRelogin({ SoundCloudRepair.Silent.Same }, { true })
        assertFailsWith<ServiceError> { core.withSoundCloud { it.search("q", 30) } }
        now += 31_000
        assertFailsWith<ServiceError> { core.withSoundCloud { it.search("q", 30) } }
        assertFalse(core.soundCloudSignedIn())

        handler = { hit -> if (hit.path == "/v2/me") ok(me) else ok(collection(scTrack(1))) }
        core.connectSoundCloud(SoundCloudCreds(newId, "new-token"))
        assertEquals(1, core.withSoundCloud { it.search("q", 30) }.size)
        assertTrue(core.soundCloudSignedIn())
    }

    @Test
    fun relogin401InBackgroundKeepsOriginalErrorAndNoStrike() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { reply(401, "{}") }
        var ready = false
        val core = core(clients(publicId = { oldId }))
        core.setSoundCloudRelogin({ SoundCloudRepair.Silent.Same }, { ready })

        val background = assertFailsWith<ServiceError> { core.withSoundCloud { it.search("q", 30) } }
        assertTrue(background.message.contains("HTTP 401"))

        // Sonar открыли: это первый отказ, а не второй
        ready = true
        now += 31_000
        val opened = assertFailsWith<ServiceError> { core.withSoundCloud { it.search("q", 30) } }
        assertEquals(SoundCloudRepair.RELOGIN_MESSAGE, opened.message)
    }

    @Test
    fun oldRefusalCannotMarkNewLoginStaleWhileWaitingForWindow() = runBlocking<Unit> {
        for (switchOnCheck in 1..2) {
            seedSoundCloud(SoundCloudCreds(oldId, "old"))
            handler = { hit -> if (hit.auth == "OAuth fresh") ok(me) else reply(401, "{}") }
            val core = core(clients(publicId = { oldId }))
            var checks = 0
            core.setSoundCloudRelogin({ SoundCloudRepair.Silent.Same }, {
                if (++checks == switchOnCheck) core.connectSoundCloud(SoundCloudCreds(newId, "fresh"))
                true
            })
            assertFailsWith<CancellationException> { core.withSoundCloud { it.account() } }
            assertEquals("fresh", core.soundCloudToken())
            assertTrue(core.soundCloudSignedIn())
            assertEquals("42", core.withSoundCloud { it.account() }.uid)
        }
    }

    @Test
    fun parallel401sShareOneSilentLogin() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit -> if (hit.auth == "OAuth fresh") ok(if (hit.path == "/v2/me") me else collection(scTrack(1))) else reply(401, "{}") }
        val asked = AtomicInteger()
        val core = core(clients(publicId = { oldId }))
        core.setSoundCloudRelogin(
            { asked.incrementAndGet(); delay(150); SoundCloudRepair.Silent.Fresh("fresh") },
            { true },
        )
        val results = (1..3).map { async { core.withSoundCloud { it.search("q", 30) } } }.map { it.await() }
        assertTrue(results.all { it.size == 1 })
        assertEquals(1, asked.get())
        assertEquals("fresh", core.soundCloudToken())
    }

    @Test
    fun missingHookCountsAsFailedSilentLogin() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { reply(401, "{}") }
        val error = assertFailsWith<ServiceError> { core(clients(publicId = { oldId })).withSoundCloud { it.search("q", 30) } }
        assertTrue(error.message.contains("HTTP 401"))
    }

    @Test
    fun otherErrorsAreNotRepaired() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { reply(500, "{}") }
        val core = core(clients(publicId = { error("client_id не нужен") }))
        val error = assertFailsWith<ServiceError> { core.withSoundCloud { it.search("q", 30) } }
        assertTrue(error.message.contains("HTTP 500"))
        assertEquals(1, hits.size)
    }

    @Test
    fun soundCloudSignedInOnlyFalseWhenRejected() = runBlocking<Unit> {
        // без токена — не проверяем и не пугаем
        seedSoundCloud(SoundCloudCreds(oldId, null))
        assertTrue(core().soundCloudSignedIn())
        assertTrue(hits.isEmpty())

        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { ok(me) }
        assertTrue(core().soundCloudSignedIn())

        handler = { reply(500, "{}") }
        assertTrue(core().soundCloudSignedIn())

        handler = { reply(401, "{}") }
        val core = core(clients(publicId = { oldId }))
        core.setSoundCloudRelogin({ SoundCloudRepair.Silent.Same }, { true })
        assertFalse(core.soundCloudSignedIn())
        now += 31_000
        assertFalse(core.soundCloudSignedIn())
    }

    @Test
    fun refreshWhenOldTakesFreshTokenOncePerSixHours() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { ok(me) }
        val outcomes = ArrayDeque(listOf<SoundCloudRepair.Silent>(SoundCloudRepair.Silent.Fresh("newtok"), SoundCloudRepair.Silent.Same))
        val asked = CopyOnWriteArrayList<String?>()
        val core = core()
        core.setSoundCloudRelogin({ old -> asked += old; outcomes.removeFirst() }, { true })

        core.refreshSoundCloudIfOld()
        assertEquals(listOf<String?>("tok"), asked)
        assertEquals("newtok", core.soundCloudToken())
        assertEquals("newtok", storedSoundCloud().creds.oauthToken)

        now += 3_600_000
        core.refreshSoundCloudIfOld()
        assertEquals(1, asked.size)

        now += 7 * 3_600_000L
        core.refreshSoundCloudIfOld()
        assertEquals(listOf<String?>("tok", "newtok"), asked)
        assertEquals("newtok", core.soundCloudToken())
    }

    @Test
    fun refreshKeepsOldTokenWhenNewOneIsRejected() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit -> if (hit.auth == "OAuth bad") reply(401, "{}") else ok(me) }
        val core = core()
        core.setSoundCloudRelogin({ SoundCloudRepair.Silent.Fresh("bad") }, { true })
        core.refreshSoundCloudIfOld()
        assertEquals("tok", core.soundCloudToken())
    }

    // Страницы

    @Test
    fun artistPageSurvivesBrokenTopTracks() = runBlocking<Unit> {
        handler = { hit ->
            when (hit.path) {
                "/v2/users/5" -> ok("""{"id": 5, "username": "Art", "followers_count": 10}""")
                "/v2/users/5/toptracks" -> reply(500, "{}")
                "/v2/users/5/albums" -> ok(collection("""{"id": 2, "title": "Al", "user": {"id": 5, "username": "Art"}}"""))
                else -> reply(404, "{}")
            }
        }
        val page = core().artist("sca:5")
        assertEquals("sca:5", page.artist.ref)
        assertTrue(page.tracks.isEmpty())
        assertEquals(listOf("scalb:2"), page.albums.map { it.ref })
    }

    @Test
    fun artistPageKeepsTracksForPlayback() = runBlocking<Unit> {
        handler = { hit ->
            when (hit.path) {
                "/v2/users/5" -> ok("""{"id": 5, "username": "Art"}""")
                "/v2/users/5/toptracks" -> ok(collection(scTrack(9)))
                "/v2/users/5/albums" -> ok(collection())
                "/v2/tracks/9" -> ok(scTrack(9))
                "/v2/media/9" -> ok("""{"url": "https://cdn.example/9.m3u8"}""")
                else -> reply(404, "{}")
            }
        }
        val core = core()
        assertEquals(listOf("sc:9"), core.artist("sca:5").tracks.map { it.ref })
        // Публичное воспроизведение заново получает авторизованную метадату.
        assertEquals(StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160"), core.stream("sc:9"))
        assertEquals(1, count("/v2/tracks/9"))
    }

    @Test
    fun albumAndPlaylistFromSoundCloud() = runBlocking<Unit> {
        handler = { hit ->
            when (hit.path) {
                "/v2/playlists/10" -> ok(
                    """{"id": 10, "title": "Al", "set_type": "album", "user": {"id": 5, "username": "Art"}, "tracks": [${scTrack(1)}]}""",
                )
                else -> reply(404, "{}")
            }
        }
        val core = core()
        val album = core.album("scalb:10")
        assertEquals("scalb:10", album.album.ref)
        assertEquals(listOf("sc:1"), album.tracks.map { it.ref })
        val playlist = core.playlist("scpl:10")
        assertEquals("scpl:10", playlist.head.ref)
        assertEquals(1, playlist.tracks.size)
    }

    @Test
    fun wrongRefsAreServiceErrors() = runBlocking<Unit> {
        val core = core()
        assertEquals("Неверная ссылка bad", assertFailsWith<ServiceError> { core.artist("bad") }.message)
        assertEquals("Неизвестный альбом zz:1", assertFailsWith<ServiceError> { core.album("zz:1") }.message)
        assertEquals("Неизвестный плейлист zz:1", assertFailsWith<ServiceError> { core.playlist("zz:1") }.message)
        assertEquals("Неверная ссылка на плейлист", assertFailsWith<ServiceError> { core.playlist("ympl:1") }.message)
        assertTrue(core.similar("bad").isEmpty())
        assertTrue(core.artistReposts("yma:1", 5).isEmpty())
        assertTrue(core.similarArtists("bad").isEmpty())
        assertTrue(core.newReleases(5).isEmpty())
        assertTrue(hits.isEmpty())
    }

    @Test
    fun retiredServiceReferencesAreUnplayable() = runBlocking<Unit> {
        val core = core()
        val page = assertFailsWith<Unplayable> { core.artist("vka:1") }
        assertEquals(FallbackReason.Unavailable, page.reason)
        assertEquals(FallbackReason.Unavailable, assertFailsWith<Unplayable> { core.stream("vk:1") }.reason)
        assertNotNull(MusicCore.retiredError("vka:1"))
        assertNull(MusicCore.retiredError("sc:1"))
    }

    @Test
    fun artistTracksSortedByPlaysAndCached() = runBlocking<Unit> {
        handler = { ok(collection(scTrack(1, plays = 10), scTrack(2, plays = 300), scTrack(3, plays = 50))) }
        val core = core()
        val list = core.artistTracks("sca:5")
        assertEquals(listOf("sc:2", "sc:3", "sc:1"), list.map { it.track.ref })
        assertEquals(1, count("/v2/users/5/tracks"))

        core.artistTracks("sca:5")
        assertEquals(1, count("/v2/users/5/tracks"))

        handler = { ok(collection(scTrack(4, plays = 1))) }
        assertEquals(listOf("sc:4"), core.artistTracks("sca:5", fresh = true).map { it.track.ref })
        assertEquals(2, count("/v2/users/5/tracks"))
        assertEquals(listOf("sc:4"), core.artistTracks("sca:5").map { it.track.ref })
    }

    @Test
    fun similarArtistsHideErrors() = runBlocking<Unit> {
        handler = { hit ->
            if (hit.path == "/v2/users/5/relatedartists") ok(collection("""{"id": 6, "username": "B"}""")) else reply(500, "{}")
        }
        val core = core()
        assertEquals(listOf("sca:6"), core.similarArtists("sca:5").map { it.ref })
        assertTrue(core.similarArtists("sca:7").isEmpty())
    }

    @Test
    fun myPlaylistsListsLikesFirstAndSkipsDuplicateOfYandexLikes() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"), ServiceAccount(name = "Ян", uid = "42"))
        seedYandex()
        handler = { hit ->
            when (hit.path) {
                "/v2/users/42/playlists_without_albums" -> ok(collection("""{"id": 1, "title": "Mix", "user": {"username": "u"}}"""))
                "/ym/users/7/playlists/list" -> ok(
                    """{"result": [{"uid": 7, "kind": 3, "title": "Мне нравится"}, {"uid": 7, "kind": 1000, "title": "Road", "owner": {"name": "me"}}]}""",
                )
                else -> reply(404, "{}")
            }
        }
        val list = core().myPlaylists().playlists
        assertEquals(listOf("scpl:likes", "scpl:1", "ympl:likes", "ympl:7:1000"), list.map { it.ref })
    }

    @Test
    fun myPlaylistsOfOneServiceSurvivesTheOtherFailing() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        seedYandex()
        handler = { reply(500, "{}") }
        assertEquals(listOf("scpl:likes", "ympl:likes"), core().myPlaylists().playlists.map { it.ref })
    }

    @Test
    fun guestCatalogAndStreamRenewOnceWithoutOpeningPersonalLibrary() = runBlocking<Unit> {
        val ids = AtomicInteger()
        handler = { hit ->
            when (hit.path) {
                "/v2/search/tracks" -> ok(collection(scTrack(9)))
                "/v2/tracks/9" -> ok(scTrack(9))
                "/v2/media/9" -> if (hit.clientId == oldId) reply(401, "{}")
                    else ok("""{"url": "https://cdn.example/9.m3u8"}""")
                else -> reply(404, "{}")
            }
        }
        val core = core(clients(publicId = { if (ids.getAndIncrement() == 0) oldId else newId }))
        assertEquals("sc:9", core.search("q", Service.Soundcloud).single().ref)
        assertFailsWith<ServiceError> { core.playlist("scpl:likes") }
        assertEquals("https://cdn.example/9.m3u8", core.stream("sc:9").url)
        assertEquals(listOf(oldId, newId), hits.filter { it.path == "/v2/media/9" }.map { it.clientId })
        assertEquals(listOf(oldId, newId), hits.filter { it.path == "/v2/tracks/9" }.map { it.clientId })
        assertEquals(2, ids.get())
        assertTrue(hits.none { it.auth != null || it.path.startsWith("/v2/users/") })
        assertNull(secrets.get("service.soundcloud"))
    }

    @Test
    fun libraryRetriesWithSameAccountAndLeavesPublicCatalogAndPlaybackAnonymous() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "fixture"))
        val likes = "/v2/users/42/track_likes"
        handler = { hit ->
            when (hit.path) {
                likes -> if (hit.clientId == oldId) reply(401, "{}")
                    else ok("""{"collection": [{"track": ${scTrack(9)}}]}""")
                "/v2/me" -> if (hit.clientId == oldId) reply(401, "{}") else ok(me)
                "/v2/search/tracks" -> ok(collection(scTrack(9)))
                "/v2/tracks/9" -> ok(scTrack(9))
                "/v2/media/9" -> ok("""{"url": "https://cdn.example/9.m3u8"}""")
                else -> reply(404, "{}")
            }
        }
        val core = core()
        val track = core.playlist("scpl:likes").tracks.single()
        assertEquals("sc:9", track.ref)
        assertEquals(track.ref, core.search("q", Service.Soundcloud).single().ref)
        assertEquals("https://cdn.example/9.m3u8", core.stream(track.ref).url)
        val personal = hits.filter { it.path == likes || it.path == "/v2/me" }
        assertEquals(listOf(oldId, newId), personal.filter { it.path == likes }.map { it.clientId })
        assertTrue(personal.all { it.auth == "OAuth fixture" })
        assertTrue((hits - personal.toSet()).all { it.auth == null })
        assertEquals("42", storedSoundCloud().account.uid)
        assertEquals(SoundCloudCreds(newId, "fixture"), storedSoundCloud().creds)
    }

    @Test
    fun soundCloudLikesNeedAToken() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, null))
        val error = assertFailsWith<ServiceError> { core().playlist("scpl:likes") }
        assertEquals("Для лайков SoundCloud нужен OAuth-токен — Профиль → Сервисы", error.message)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun soundCloudLikesPlaylist() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"), ServiceAccount(name = "Ян", uid = "42"))
        handler = { ok("""{"collection": [{"track": ${scTrack(1)}}, {"track": ${scTrack(2)}}]}""") }
        val page = core().playlist("scpl:likes")
        assertEquals("scpl:likes", page.head.ref)
        assertEquals(2, page.head.trackCount)
        assertEquals(listOf("sc:1", "sc:2"), page.tracks.map { it.ref })
    }

    // Поток

    private fun streamHandler(policy: String = "ALLOW") {
        handler = { hit ->
            when (hit.path) {
                "/v2/tracks/9" -> ok(scTrack(9, policy = policy))
                "/v2/media/9" -> ok("""{"url": "https://cdn.example/9.m3u8"}""")
                else -> reply(404, "{}")
            }
        }
    }

    @Test
    fun publicPlaybackAndSearchIgnoreRejectedPersonalToken() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit ->
            if (hit.auth != null) reply(401, "{}") else when (hit.path) {
                "/v2/tracks/9" -> ok(scTrack(9))
                "/v2/media/9" -> ok("""{"url": "https://cdn.example/9.m3u8"}""")
                "/v2/search/tracks" -> ok(collection(scTrack(9)))
                else -> reply(404, "{}")
            }
        }
        val core = core()
        assertEquals(1, core.search("q", Service.Soundcloud).size)
        assertEquals(StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160"), core.stream("sc:9"))
        assertTrue(hits.none { it.auth != null })
        assertEquals("tok", core.soundCloudToken())
    }

    @Test
    fun monetizedHlsUsesOfferedSoundCloudVariant() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit ->
            when (hit.path) {
                "/v2/tracks/9" -> ok(scTrack(9, policy = "MONETIZE"))
                "/v2/media/9" -> ok("""{"url": "https://cdn.example/9.m3u8"}""")
                else -> reply(404, "{}")
            }
        }
        assertEquals(StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160"), core().stream("sc:9"))
        assertEquals(listOf(false, false), hits.map { it.auth != null })
    }

    @Test
    fun monetizedTracksNeedExplicitStreamingAndSupportedFormat() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        val card = scTrack(9, policy = "MONETIZE")
        for (body in listOf(
            card.replace("true", "false"),
            card.replace(""""streamable": true,""", ""),
            card.replace(""""track_authorization": "auth",""", ""),
            card.replace(""""hls"""", """"cbc-encrypted-hls""""),
            card.replace(""""hls"""", """"ctr-encrypted-hls""""),
            card.replace(""""title": "T9"""", """"access": "blocked""""),
            card.replace(""""title": "T9"""", """"access": "preview""""),
        )) {
            handler = { hit -> if (hit.path == "/v2/tracks/9") ok(body) else reply(404, "{}") }
            assertFailsWith<Unplayable> { core().stream("sc:9") }
        }
        assertEquals(0, count("/v2/media/9"))
    }

    @Test
    fun incompleteGuestCardUsesFreshConnectedAccountBeforeFallback() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        val guest = scTrack(9).replace("\"track_authorization\": \"auth\",", "")
        handler = { hit ->
            when (hit.path) {
                "/v2/tracks/9" -> ok(if (hit.auth == null) guest else scTrack(9))
                "/v2/media/9" -> ok("""{"url": "https://cdn.example/9.m3u8"}""")
                else -> reply(404, "{}")
            }
        }
        assertEquals(StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160"), core().stream("sc:9"))
        assertEquals(listOf(false, true, true), hits.map { it.auth != null })
        assertEquals(2, count("/v2/tracks/9"))
        assertEquals(1, count("/v2/media/9"))
    }

    @Test
    fun usableSoundCloudVariantWinsBeforeTryingAccount() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        val broken = """{"preset":"aac_256k","format":{"protocol":"hls","mime_type":"audio/mp4"}}"""
        val guest = scTrack(9).replace("\"transcodings\": [", "\"transcodings\": [$broken,")
        handler = { hit ->
            when (hit.path) {
                "/v2/tracks/9" -> ok(guest)
                "/v2/media/9" -> ok("""{"url": "https://cdn.example/9.m3u8"}""")
                else -> reply(404, "{}")
            }
        }
        assertEquals(StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160"), core().stream("sc:9"))
        assertEquals(listOf(false, false), hits.map { it.auth != null })
    }

    @Test
    fun connectedAccountMustConfirmAccessForSameTrack() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        val guest = scTrack(9).replace("\"streamable\": true", "\"streamable\": false")
        handler = { hit ->
            if (hit.path == "/v2/tracks/9") ok(if (hit.auth == null) guest else scTrack(9, policy = "BLOCK"))
            else reply(404, "{}")
        }
        assertFailsWith<Unplayable> { core().stream("sc:9") }
        assertEquals(listOf(false, true), hits.map { it.auth != null })
        assertEquals(0, count("/v2/media/9"))
    }

    @Test
    fun privateOrBlockedPublicMetadataDoesNotAuthorizeStream() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit ->
            when (hit.path) {
                "/v2/tracks/9" -> ok(scTrack(9, policy = "BLOCK"))
                "/v2/media/9" -> error("Blocked track must not request stream")
                else -> reply(401, "{}")
            }
        }
        assertFailsWith<Unplayable> { core().stream("sc:9") }
        assertEquals(0, count("/v2/media/9"))
    }

    @Test
    fun guestRequiresExactIdentityAndFreshAuthorization() = runBlocking<Unit> {
        val privateJson = scTrack(9).replace("\"sharing\": \"public\"", "\"sharing\": \"private\"")
        val missingGrant = scTrack(9).replace("\"track_authorization\": \"auth\",", "")
        for (metadata in listOf(scTrack(10), privateJson, missingGrant,
            scTrack(9, policy = "SNIP").replace("\"snipped\": true", "\"snipped\": false"))) {
            handler = { hit -> if (hit.path == "/v2/tracks/9") ok(metadata) else error("Invalid metadata cannot resolve media") }
            assertFailsWith<Unplayable> { core().stream("sc:9") }
        }
        assertEquals(0, count("/v2/media/9"))
    }

    @Test
    fun backgroundRefusalRechecksOnForegroundEvenAfterPublicPlayback() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit ->
            if (hit.auth != null) reply(401, "{}") else when (hit.path) {
                "/v2/tracks/9" -> ok(scTrack(9))
                "/v2/media/9" -> ok("""{"url": "https://cdn.example/9.m3u8"}""")
                else -> reply(404, "{}")
            }
        }
        val core = core(clients(publicId = { oldId }))
        var foreground = false
        core.setSoundCloudRelogin({ SoundCloudRepair.Silent.Same }, { foreground })
        val banner = async(start = CoroutineStart.UNDISPATCHED) { core.reloginNeeded.first() }
        assertFailsWith<ServiceError> { core.withSoundCloud { it.account() } }
        assertFalse(banner.isCompleted)
        assertIs<StreamSource.Hls>(core.stream("sc:9"))
        foreground = true
        core.checkSoundCloudOnForeground()
        withTimeout(5_000) { banner.await() }
        assertFalse(core.soundCloudSignedIn())
    }

    @Test
    fun deniedResourceWithHealthyAccountDoesNotShowBanner() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit -> if (hit.path == "/v2/me") ok(me) else reply(403, "{}") }
        val core = core()
        assertFailsWith<ServiceError> { core.withSoundCloud { it.trackJson("9") } }
        assertTrue(core.soundCloudSignedIn())
    }

    @Test
    fun soundCloudStreamObtainsFreshGrantForEveryResolution() = runBlocking<Unit> {
        streamHandler()
        val core = core()
        val expected = StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160")
        repeat(3) { assertEquals(expected, core.stream("sc:9")) }
        assertEquals(3, count("/v2/tracks/9"))
        assertEquals(3, count("/v2/media/9"))
    }

    @Test
    fun freshAndSafeSkipCacheAndAskTrackAgain() = runBlocking<Unit> {
        streamHandler()
        val core = core()
        core.stream("sc:9")
        assertEquals(1, count("/v2/tracks/9"))
        core.stream("sc:9", fresh = true)
        assertEquals(2, count("/v2/tracks/9"))
        assertEquals(2, count("/v2/media/9"))
        core.stream("sc:9", safe = true)
        assertEquals(3, count("/v2/tracks/9"))
    }

    @Test
    fun snippetOnlyTrackIsUnplayableWithPreview() = runBlocking<Unit> {
        streamHandler(policy = "SNIP")
        val error = assertFailsWith<Unplayable> { core().stream("sc:9") }
        assertEquals(FallbackReason.Preview, error.reason)
        assertEquals(StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160"), error.preview)
    }

    @Test
    fun streamOfUnsupportedOrBrokenRefs() = runBlocking<Unit> {
        val core = core()
        val spotify = assertFailsWith<Unplayable> { core.stream("sp:4cOdK2wGLETKBW3PvgPWqT") }
        assertEquals(FallbackReason.Premium, spotify.reason)
        assertEquals("Spotify: нужен резервный сервис", spotify.message)
        assertEquals("Неверный трек bad", assertFailsWith<ServiceError> { core.stream("bad") }.message)
        assertEquals("Неверный трек sc:", assertFailsWith<ServiceError> { core.stream("sc:") }.message)
        assertEquals("Неизвестный источник в zz:1", assertFailsWith<ServiceError> { core.stream("zz:1") }.message)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun yandexStreamWithoutConnectionFails() = runBlocking<Unit> {
        assertFailsWith<ServiceError> { core().stream("ym:1") }
        assertTrue(hits.isEmpty())
    }

    // Ссылки

    private fun resolveHandler(json: String) {
        handler = { hit -> if (hit.path == "/v2/resolve") ok(json) else reply(404, "{}") }
    }

    @Test
    fun resolvesSoundCloudTrack() = runBlocking<Unit> {
        resolveHandler(scTrack(1).replaceFirst("{", """{"kind": "track","""))
        val found = core().resolveLink("https://soundcloud.com/a/b?si=1")
        assertEquals("sc:1", assertIs<LinkItem.FoundTrack>(found).track.ref)
        assertEquals("https://soundcloud.com/a/b", hits.single().query.queryParameter("url"))
    }

    @Test
    fun resolvesShortSoundCloudLinkThroughLandedPage() = runBlocking<Unit> {
        resolveHandler(scTrack(1).replaceFirst("{", """{"kind": "track","""))
        val asked = CopyOnWriteArrayList<String>()
        val core = core(clients(landed = { asked += it; "https://soundcloud.com/a/b?ref=x" }))
        assertIs<LinkItem.FoundTrack>(core.resolveLink("https://on.soundcloud.com/AbC123"))
        assertEquals(listOf("https://on.soundcloud.com/AbC123"), asked)
        assertEquals("https://soundcloud.com/a/b", hits.single().query.queryParameter("url"))
    }

    @Test
    fun shortLinkThatLeadsNowhereIsNothingFound() = runBlocking<Unit> {
        val core = core(clients(landed = { "https://soundcloud.com/" }))
        val error = assertFailsWith<ServiceError> { core.resolveLink("https://on.soundcloud.com/AbC123") }
        assertEquals("SoundCloud: по ссылке ничего не нашлось", error.message)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun resolvesSoundCloudUserAlbumAndPlaylist() = runBlocking<Unit> {
        val core = core()
        resolveHandler("""{"kind": "user", "id": 5, "username": "Art"}""")
        assertEquals("sca:5", assertIs<LinkItem.FoundArtist>(core.resolveLink("https://soundcloud.com/art")).artist.ref)

        resolveHandler("""{"kind": "playlist", "id": 7, "title": "Al", "set_type": "ep", "user": {"id": 5, "username": "Art"}}""")
        assertEquals("scalb:7", assertIs<LinkItem.FoundAlbum>(core.resolveLink("https://soundcloud.com/art/sets/al")).album.ref)

        resolveHandler("""{"kind": "playlist", "id": 8, "title": "Mix", "set_type": "", "user": {"username": "Art"}}""")
        assertEquals("scpl:8", assertIs<LinkItem.FoundPlaylist>(core.resolveLink("https://soundcloud.com/art/sets/mix")).playlist.ref)

        resolveHandler("""{"kind": "group"}""")
        assertFailsWith<ServiceError> { core.resolveLink("https://soundcloud.com/groups/x") }
    }

    @Test
    fun resolvesYandexTrackAndRequiresConnection() = runBlocking<Unit> {
        val missing = assertFailsWith<ServiceError> { core().resolveLink("https://music.yandex.ru/album/5/track/7") }
        assertEquals("Яндекс Музыка не подключена — открой Профиль → Сервисы", missing.message)
        assertTrue(hits.isEmpty())

        seedYandex()
        handler = { hit ->
            if (hit.path == "/ym/tracks") ok("""{"result": [{"id": 7, "title": "T", "artists": [{"id": 2, "name": "N"}]}]}""") else reply(404, "{}")
        }
        val found = core().resolveLink("https://music.yandex.ru/album/5/track/7")
        assertEquals("ym:7", assertIs<LinkItem.FoundTrack>(found).track.ref)
    }

    @Test
    fun linksThatAreNotOpenedOnAndroid() = runBlocking<Unit> {
        val core = core()
        for (invalid in listOf("просто текст", "https://vk.com/music/playlist/1_2?private=example")) {
            assertEquals("Это не ссылка на трек, альбом, артиста или плейлист музыкального сервиса",
                assertFailsWith<ServiceError> { core.resolveLink(invalid) }.message)
        }
        // Публичные списки Apple и Deezer переносим через экран импорта.
        for (collection in listOf("https://music.apple.com/ru/album/example/123", "https://music.apple.com/ru/playlist/example/pl.test", "https://www.deezer.com/album/123")) {
            assertEquals(CATALOG_GUIDE, assertFailsWith<ServiceError> { core.resolveLink(collection) }.message)
        }
        // Ссылки на отдельную песню из альбома Apple и на VK обрабатывает экран поиска.
        for (external in listOf("https://music.apple.com/ru/album/example/123?i=456",
            "https://vk.com/music/playlist/1_2", "https://vk.com/audio1_2")) {
            assertEquals(CATALOG_EXTERNAL, assertFailsWith<ServiceError> { core.resolveLink(external) }.message)
        }
        // трек Spotify открывается через ядро Spotify: без входа — просьба подключить; YouTube Music — пока заглушка
        val track = assertFailsWith<ServiceError> { core.resolveLink("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT") }
        assertEquals(Spotify.NOT_CONNECTED, track.message)
        val youtube = assertFailsWith<ServiceError> { core.resolveLink("https://music.youtube.com/watch?v=dQw4w9WgXcQ") }
        assertTrue(youtube.message.contains("ссылки на отдельные треки пока не открываются"))
        // альбом Spotify открывается через ядро Spotify: без входа — просьба подключить, без запросов
        val album = assertFailsWith<ServiceError> { core.resolveLink("https://open.spotify.com/album/4cOdK2wGLETKBW3PvgPWqT") }
        assertEquals(Spotify.NOT_CONNECTED, album.message)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun followRedirectsReturnsLandingAddress() = runBlocking<Unit> {
        handler = { hit ->
            if (hit.path == "/short") {
                MockResponse.Builder().code(302).addHeader("Location", server.url("/final/page").toString()).build()
            } else {
                ok("<html></html>")
            }
        }
        assertEquals(server.url("/final/page").toString(), followRedirects(server.url("/short").toString()))
    }

    // Чтение входа не на вызывающем потоке; отмена хука тихого входа

    /** Хранилище, чьё чтение стоит на замке: читает значение сразу, а отдаёт после `gate` — чтобы поймать гонки с загрузкой. */
    private fun gatedStore(gate: CountDownLatch, readOn: AtomicReference<Thread?> = AtomicReference()) = object : SecretStore by secrets {
        override fun get(key: String): String? {
            readOn.compareAndSet(null, Thread.currentThread())
            val value = secrets.get(key)
            gate.await(5, TimeUnit.SECONDS)
            return value
        }
    }

    @Test
    fun credentialSnapshotHasKeysAndAccountNames() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        seedYandex()

        val snapshot = core().credentialSnapshot()

        assertEquals(setOf(Service.Soundcloud, Service.Yandex), snapshot.keys)
        assertEquals(mapOf("client_id" to oldId, "oauth_token" to "tok"), snapshot.getValue(Service.Soundcloud).fields)
        assertEquals("Ян", snapshot.getValue(Service.Soundcloud).accountName)
        assertTrue(snapshot.getValue(Service.Yandex).fields.getValue("token")!!.isNotEmpty())
    }

    @Test
    fun credentialSnapshotWaitsForStoredLogin() = runBlocking<Unit> {
        seedYandex()
        val gate = CountDownLatch(1)
        val core = MusicCore(gatedStore(gate), clients(), clockMs = { now })
        val snapshot = async(Dispatchers.Default) { core.credentialSnapshot() }

        delay(100)
        assertFalse(snapshot.isCompleted, "пустой снимок до чтения диска — это «всё отключено»")
        gate.countDown()

        assertEquals(setOf(Service.Yandex), withTimeout(5_000) { snapshot.await() }.keys)
    }

    @Test
    fun storedLoginIsReadOffCallerThreadAndStatusFillsLater() = runBlocking<Unit> {
        seedYandex()
        val gate = CountDownLatch(1)
        val readOn = AtomicReference<Thread?>()

        val core = MusicCore(gatedStore(gate, readOn), clients(), clockMs = { now })

        assertEquals(MusicCore.Status(), core.status.value) // создание не ждёт диск
        gate.countDown()
        val status = withTimeout(5_000) { core.status.first { it.yandex != null } }
        assertEquals("7", status.yandex?.uid)
        assertNotEquals(Thread.currentThread(), readOn.get())
    }

    @Test
    fun requestWaitsForStoredLoginInsteadOfUsingPublicKey() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { ok(collection(scTrack(1))) }
        val gate = CountDownLatch(1)
        val core = MusicCore(gatedStore(gate), clients(), clockMs = { now })

        val search = async { core.withSoundCloud { it.search("q", 30) } }
        delay(100)
        assertFalse(search.isCompleted)
        gate.countDown()

        assertEquals(1, withTimeout(5_000) { search.await() }.size)
        assertEquals("OAuth tok", hits.single().auth)
    }

    @Test
    fun disconnectBeforeLoadFinishesIsNotUndoneByLoad() = runBlocking<Unit> {
        seedYandex()
        val gate = CountDownLatch(1)
        val core = MusicCore(gatedStore(gate), clients(), clockMs = { now })

        core.disconnect(Service.Yandex)
        gate.countDown()
        core.withSoundCloud { } // дождаться конца чтения

        assertFalse(core.hasYandex)
        assertNull(core.status.value.yandex)
        assertNull(secrets.get("service.yandex"))
    }

    @Test
    fun cancelledReloginHookDoesNotBlockNextAttempt() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit -> if (hit.auth == "OAuth fresh") ok(if (hit.path == "/v2/me") me else collection(scTrack(1))) else reply(401, "{}") }
        val asked = AtomicInteger()
        val core = core(clients(publicId = { oldId }))
        core.setSoundCloudRelogin(
            { if (asked.incrementAndGet() == 1) throw CancellationException("окно закрыли") else SoundCloudRepair.Silent.Fresh("fresh") },
            { true },
        )

        assertFailsWith<CancellationException> { core.withSoundCloud { it.search("q", 30) } }
        assertEquals(1, asked.get())

        assertEquals(1, core.withSoundCloud { it.search("q", 30) }.size)
        assertEquals(2, asked.get())
        assertEquals("fresh", core.soundCloudToken())
    }

    @Test
    fun crashedReloginHookDoesNotBlockNextAttempt() = runBlocking<Unit> {
        seedSoundCloud(SoundCloudCreds(oldId, "tok"))
        handler = { hit -> if (hit.auth == "OAuth fresh") ok(if (hit.path == "/v2/me") me else collection(scTrack(1))) else reply(401, "{}") }
        val asked = AtomicInteger()
        val core = core(clients(publicId = { oldId }))
        core.setSoundCloudRelogin(
            { if (asked.incrementAndGet() == 1) error("WebView упал") else SoundCloudRepair.Silent.Fresh("fresh") },
            { true },
        )

        assertFailsWith<ServiceError> { core.withSoundCloud { it.search("q", 30) } }
        now += 60_000 // мимо повтора исхода «окно не вышло»

        assertEquals(1, core.withSoundCloud { it.search("q", 30) }.size)
        assertEquals(2, asked.get())
    }

    // Мелочи компаньона

    @Test
    fun helpers() {
        assertTrue(MusicCore.hasAllTracks("sca:1"))
        assertTrue(MusicCore.hasAllTracks("yma:1"))
        assertFalse(MusicCore.hasAllTracks("yta:1"))
        assertTrue(MusicCore.isAuthError(ServiceError("SoundCloud: HTTP 403")))
        assertFalse(MusicCore.isAuthError(ServiceError("SoundCloud: HTTP 500")))
    }
}
