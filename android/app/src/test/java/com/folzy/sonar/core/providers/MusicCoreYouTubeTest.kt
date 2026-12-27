package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * YouTube Music в ядре (`MusicCoreYouTube.kt`): вход по cookie и его хранение, гость, поток с повтором,
 * «Лайки» и плейлисты, поиск в резерве. Те же случаи, что у `MusicCore.swift` на iPhone.
 */
class MusicCoreYouTubeTest {
    private class Hit(val path: String, val body: JsonElement, val authorization: String?)

    private lateinit var server: MockWebServer
    private val hits = CopyOnWriteArrayList<Hit>()
    private val secrets = InMemorySecretStore()
    private val visitors = AtomicInteger()

    @Volatile
    private var handler: (Hit) -> MockResponse = { reply(404, "{}") }

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = runCatching { SonarJson.parseToJsonElement(request.body?.utf8().orEmpty()) }.getOrDefault(JsonNull)
                    val hit = Hit(request.url.encodedPath, body, request.headers["Authorization"])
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

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/yt/yt_$name.json")) { "нет фикстуры $name" }.use { it.readBytes().decodeToString() }

    private fun base(path: String) = server.url(path).toString().trimEnd('/')

    private fun core() = MusicCore(
        secrets,
        ServiceClients(
            soundCloud = { SoundCloud(it.clientId, it.oauthToken, apiBase = base("/v2")) },
            yandex = { Yandex(it, baseUrl = base("/ym")) },
            youtube = { YouTube(it, apiBase = base("/yt"), playerUrl = base("/ytp"), nowSeconds = { 1_700_000_000L }) },
            youTubeVisitor = { "VISITOR-${visitors.incrementAndGet()}" },
            publicClientId = { "n".repeat(32) },
        ),
        ioDispatcher = Dispatchers.Unconfined,
    )

    private val cookie = "HSID=a; SAPISID=abcSAPISID"

    private val accountReply = """{"actions": [{"openPopupAction": {"popup": {"multiPageMenuRenderer": {"header": {"activeAccountHeaderRenderer": {
        "accountName": {"runs": [{"text": "Folzy"}]}}}}}}}]}"""

    private fun routes(hit: Hit): MockResponse = when {
        hit.path == "/yt/account/account_menu" -> reply(200, accountReply)
        hit.path == "/ytp" -> reply(200, fixture("player_ios"))
        hit.path == "/yt/search" -> reply(200, fixture("search_songs"))
        hit.path == "/yt/browse" && hit.body["browseId"].string == "FEmusic_liked_playlists" -> reply(200, """{"items": []}""")
        hit.path == "/yt/browse" -> reply(200, fixture("playlist"))
        else -> reply(404, "{}")
    }

    // region Вход

    @Test
    fun staleYouTubeSyncCannotInstallAnAlreadyValidatedAccount() = runBlocking<Unit> {
        handler = ::routes
        val core = core()
        val guard = CredentialCommit { throw java.util.concurrent.CancellationException("Account changed") }
        assertFailsWith<java.util.concurrent.CancellationException> { core.connectYouTube(cookie, guard) }
        assertNull(secrets.get("service.youtube"))
        assertNull(core.status.value.youtube)
    }

    @Test
    fun connectNormalizesCookieChecksAccountAndStoresEncryptedVaultEntry() = runBlocking<Unit> {
        handler = ::routes
        val core = core()

        val account = core.connectYouTube("Cookie: $cookie;;")

        assertEquals("Folzy", account.name)
        assertEquals("Folzy", core.status.value.youtube?.name)
        assertNull(core.status.value.soundCloud)
        val stored = assertNotNull(secrets.get("service.youtube"))
        assertTrue(stored.contains("SAPISID=abcSAPISID"))
        // проверка входа — подписанный запрос с cookie
        assertEquals(YouTubeAuth.sapisidHash("abcSAPISID", 1_700_000_000L), hits.single().authorization)
        assertEquals(mapOf("cookie" to cookie), core.credentialSnapshot().getValue(Service.Youtube).fields)
    }

    @Test
    fun connectWithCookieWithoutSapisidFailsAndStoresNothing() = runBlocking<Unit> {
        val core = core()

        assertFailsWith<ServiceError> { core.connectYouTube("SID=1") }

        assertNull(secrets.get("service.youtube"))
        assertNull(core.status.value.youtube)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun rejectedCookieIsNotStored() = runBlocking<Unit> {
        handler = { reply(401, "{}") }
        val core = core()

        assertFailsWith<ServiceError> { core.connectYouTube(cookie) }

        assertNull(secrets.get("service.youtube"))
        assertNull(core.status.value.youtube)
    }

    @Test
    fun storedLoginIsReadOnNextLaunchAndDisconnectRemovesIt() = runBlocking<Unit> {
        handler = ::routes
        core().connectYouTube(cookie)

        val next = core()
        assertEquals(mapOf("cookie" to cookie), next.credentialSnapshot().getValue(Service.Youtube).fields)
        assertEquals("Folzy", next.status.value.youtube?.name)

        next.disconnect(Service.Youtube)
        assertNull(secrets.get("service.youtube"))
        assertNull(next.status.value.youtube)
        assertTrue(next.credentialSnapshot().isEmpty())
    }

    // endregion

    // region Гость и вход

    @Test
    fun searchWorksAsGuestWithoutLogin() = runBlocking<Unit> {
        handler = ::routes

        val tracks = core().search("peep", Service.Youtube)

        assertEquals(4, tracks.size)
        assertNull(hits.single().authorization, "без входа запрос не подписан")
    }

    @Test
    fun connectedSearchIsSigned() = runBlocking<Unit> {
        handler = ::routes
        val core = core()
        core.connectYouTube(cookie)
        hits.clear()

        core.search("peep", Service.Youtube)

        assertNotNull(hits.single().authorization)
    }

    @Test
    fun youTubeIsSearchableForFallbackWithoutLogin() = runBlocking<Unit> {
        handler = ::routes
        val core = core()

        assertTrue(core.canSearch(ServiceID.Yt))
        assertTrue(core.search("q", Service.Youtube).isNotEmpty())
    }

    // endregion

    // region Поток

    @Test
    fun streamTakesGuestVisitorAndPicksAac() = runBlocking<Unit> {
        handler = ::routes
        val core = core()
        core.connectYouTube(cookie)
        hits.clear()

        val source = core.stream("yt:dQw4w9WgXcQ")

        val file = assertIs<StreamSource.File>(source)
        assertEquals("AAC 128", file.quality)
        val hit = hits.single()
        assertEquals("/ytp", hit.path)
        assertNull(hit.authorization, "поток берётся гостем: VISIONOS подпись cookie не принимает")
        assertEquals("VISITOR-1", hit.body["context"]["client"]["visitorData"].string)
    }

    @Test
    fun streamIsCachedAndFreshAsksAgainWithNewVisitor() = runBlocking<Unit> {
        handler = ::routes
        val core = core()

        core.stream("yt:dQw4w9WgXcQ")
        core.stream("yt:dQw4w9WgXcQ")
        assertEquals(1, hits.count { it.path == "/ytp" })

        core.stream("yt:dQw4w9WgXcQ", fresh = true)
        assertEquals(2, hits.count { it.path == "/ytp" })
        assertEquals("VISITOR-2", hits.last().body["context"]["client"]["visitorData"].string)
    }

    @Test
    fun failedStreamIsRetriedOnceWithFreshVisitor() = runBlocking<Unit> {
        val first = AtomicInteger()
        handler = { hit ->
            if (hit.path == "/ytp" && first.incrementAndGet() == 1) {
                reply(200, """{"playabilityStatus": {"status": "LOGIN_REQUIRED", "reason": "Sign in"}}""")
            } else {
                routes(hit)
            }
        }

        val source = core().stream("yt:dQw4w9WgXcQ")

        assertIs<StreamSource.File>(source)
        val player = hits.filter { it.path == "/ytp" }
        assertEquals(2, player.size)
        assertEquals("VISITOR-1", player[0].body["context"]["client"]["visitorData"].string)
        assertEquals("VISITOR-2", player[1].body["context"]["client"]["visitorData"].string)
    }

    @Test
    fun secondFailureReachesTheCallerWithReason() = runBlocking<Unit> {
        handler = { reply(200, """{"playabilityStatus": {"status": "UNPLAYABLE", "reason": "Недоступно"}}""") }

        val error = assertFailsWith<ServiceError> { core().stream("yt:dQw4w9WgXcQ") }

        assertEquals("YouTube Music: трек не играется (Недоступно)", error.message)
        assertEquals(2, hits.count { it.path == "/ytp" })
    }

    @Test
    fun brokenVideoIdNeverReachesTheNetwork() = runBlocking<Unit> {
        val core = core()

        assertEquals("YouTube Music: неверный id трека", assertFailsWith<ServiceError> { core.stream("yt:bad/id") }.message)
        assertEquals("YouTube Music: неверный id трека", assertFailsWith<ServiceError> { core.stream("yt:short") }.message)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun youTubeQualityChangeDropsCachedStreams() = runBlocking<Unit> {
        handler = ::routes
        val core = core()
        core.stream("yt:dQw4w9WgXcQ")

        core.configure(maxKbps = 320, soundCloudViaYandex = false, youTubeHigh = false)
        core.stream("yt:dQw4w9WgXcQ")

        assertEquals(2, hits.count { it.path == "/ytp" })
    }

    @Test
    fun qualitySettingKeepsHighUnlessNormal() {
        assertTrue(MusicCore.youTubeHigh(null))
        assertTrue(MusicCore.youTubeHigh("high"))
        assertTrue(MusicCore.youTubeHigh("opus"))
        assertFalse(MusicCore.youTubeHigh("normal"))
    }

    // endregion

    // region Плейлисты

    @Test
    fun myPlaylistsStartWithLikesWhenSignedIn() = runBlocking<Unit> {
        handler = ::routes
        val core = core()
        assertTrue(core.myPlaylists().playlists.isEmpty(), "без входа библиотеки нет")

        core.connectYouTube(cookie)
        val lists = core.myPlaylists().playlists

        assertEquals(YOUTUBE_LIKES_REF, lists.first().ref)
        assertEquals("ytpl:likes", lists.first().ref)
        assertEquals(YouTube.LIKES_TITLE, lists.first().title)
        assertEquals("Folzy", lists.first().owner)
    }

    @Test
    fun likesNeedLoginButOtherPlaylistsDont() = runBlocking<Unit> {
        handler = ::routes
        val core = core()

        assertEquals(YouTube.NOT_CONNECTED, assertFailsWith<ServiceError> { core.playlist("ytpl:likes") }.message)
        assertTrue(hits.isEmpty())

        val open = core.playlist("ytpl:PLwNv9Hhd8gZjNoQdpd2kBa3fwXNeJjzDX")
        assertEquals("500 Greatest Love Songs Of All Time", open.head.title)
        assertNull(hits.first().authorization)
    }

    @Test
    fun likesLoadSignedWithOwnTitle() = runBlocking<Unit> {
        handler = ::routes
        val core = core()
        core.connectYouTube(cookie)
        hits.clear()

        val likes = core.playlist("ytpl:likes")

        assertEquals(YouTube.LIKES_TITLE, likes.head.title)
        assertEquals("VLLM", hits.first().body["browseId"].string)
        assertNotNull(hits.first().authorization)
    }

    // endregion

    @Test
    fun youTubeFallbackIsNotMarkedAsLaterAnymore() = runBlocking<Unit> {
        handler = ::routes
        val message = runCatching { core().artist("yta:UCxcyWcW0kZFGRyetDHr3UuA") }.exceptionOrNull()?.message.orEmpty()

        assertFalse(message.contains("появится позже"), message)
    }
}
