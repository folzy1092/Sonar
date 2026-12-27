package com.folzy.sonar.core.providers

import com.folzy.sonar.core.account.MusicCoreCredentialHost
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Spotify в ядре (`SpotifyCore.kt`, `MusicCoreSpotify.kt`): вход по `sp_dc` и его хранение, плейлисты, альбом и
 * исполнитель, чужой id, воспроизведение через резервный сервис. Сеть — MockWebServer: токен веб-плеера, GraphQL
 * (ответ по имени операции — из фикстур `resources/sp`), SoundCloud для резерва.
 */
class MusicCoreSpotifyTest {
    /** Запрос к серверу: путь, имя операции GraphQL (для `/gql`), его `offset`, заголовки токена. */
    private class Hit(val path: String, val operation: String?, val offset: Int?, val authorization: String?, val cookie: String?, val query: String?)

    private lateinit var server: MockWebServer
    private val hits = CopyOnWriteArrayList<Hit>()
    private val secrets = InMemorySecretStore()
    private val totp = SpotifyTotp(remoteUrl = "http://127.0.0.1:1/never", nowMs = { 1_700_000_000_000L })
    private val hashes = SpotifyHashes(webPlayerUrl = "http://127.0.0.1:1/never")

    private val spDc = "AQBtestSpDcValue0123456789abcdef"
    private val id = "3xqcAMgjHGrv3ElA51zZRj"

    @Volatile
    private var tokenBody: () -> String = { tokenJson() }

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = runCatching { SonarJson.parseToJsonElement(request.body?.utf8().orEmpty()) }.getOrDefault(JsonNull)
                    val hit = Hit(
                        path = request.url.encodedPath,
                        operation = body["operationName"].string,
                        offset = body["variables"]["offset"].let { (it as? JsonPrimitive)?.content?.toIntOrNull() },
                        authorization = request.headers["Authorization"],
                        cookie = request.headers["Cookie"],
                        query = request.url.query,
                    )
                    hits += hit
                    return route(hit)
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
        checkNotNull(javaClass.getResourceAsStream("/sp/sp_$name.json")) { "нет фикстуры $name" }.use { it.readBytes().decodeToString() }

    private fun tokenJson(anonymous: Boolean = false) =
        """{"accessToken":"BQtest","accessTokenExpirationTimestampMs":${System.currentTimeMillis() + 3_600_000},"isAnonymous":$anonymous}"""

    private fun route(hit: Hit): MockResponse = when {
        hit.path == "/token" -> reply(200, tokenBody())
        hit.path == "/gql" -> gql(hit)
        hit.path == "/v2/search/tracks" -> reply(200, """{"collection": [${scJson()}]}""")
        hit.path == "/v2/tracks/9" -> reply(200, scJson())
        hit.path == "/v2/media/9" -> reply(200, """{"url": "https://cdn.example/9.m3u8"}""")
        else -> reply(404, "{}")
    }

    /** Фикстура по операции; следующие страницы (offset > 0) — пустые, чтобы листание закончилось. */
    private fun gql(hit: Hit): MockResponse {
        val name = when (hit.operation) {
            "profileAttributes" -> "profile"
            "accountAttributes" -> "account"
            "searchTracks" -> "search_tracks"
            "searchDesktop" -> "search_desktop"
            "fetchLibraryTracks" -> "library_tracks"
            "libraryV3" -> "library_v3"
            "fetchPlaylist" -> "playlist"
            "queryArtistOverview" -> "artist_overview"
            "queryArtistDiscographyAll" -> "discography_all"
            "getAlbum" -> "album"
            "getTrack" -> "track"
            else -> return reply(404, "{}")
        }
        return if ((hit.offset ?: 0) > 0) reply(200, """{"data":{}}""") else reply(200, fixture(name))
    }

    private fun scJson() =
        """{"id": 9, "title": "Song", "policy": "ALLOW", "sharing": "public", "streamable": true, "duration": 100000, "track_authorization": "auth",
            "user": {"id": 5, "username": "A"},
            "media": {"transcodings": [{"url": "${base("/v2/media/9")}", "preset": "aac_160k", "snipped": false,
              "format": {"protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\""}}]}}"""

    private fun base(path: String) = server.url(path).toString().trimEnd('/')

    private fun gqlHits() = hits.count { it.path == "/gql" }

    private fun core() = MusicCore(
        secrets,
        ServiceClients(
            soundCloud = { SoundCloud(it.clientId, it.oauthToken, apiBase = base("/v2")) },
            yandex = { Yandex(it, baseUrl = base("/ym")) },
            youtube = { YouTube(it, apiBase = base("/yt"), playerUrl = base("/ytp")) },
            youTubeVisitor = { "VISITOR" },
            publicClientId = { "n".repeat(32) },
            landedUrl = { it },
            spotify = { creds, tokens ->
                Spotify(creds, tokens, totp = totp, hashes = hashes, tokenUrl = base("/token"), gqlUrl = base("/gql"))
            },
        ),
        { null },
        clockMs = { 1_700_000_000_000L },
        ioDispatcher = Dispatchers.Unconfined,
    )

    private fun seedSpotify() = secrets.put(
        "service.spotify",
        SonarJson.encodeToString(
            StoredService.serializer(SpotifyCreds.serializer()),
            StoredService(SpotifyCreds(spDc), ServiceAccount(name = "Tester", uid = "testuser")),
        ),
    )

    // Вход

    @Test
    fun staleSpotifySyncCannotInstallAnAlreadyValidatedAccount() = runBlocking<Unit> {
        val core = core()
        val guard = CredentialCommit { throw java.util.concurrent.CancellationException("Account changed") }
        assertFailsWith<java.util.concurrent.CancellationException> { core.connectSpotify(spDc, guard) }
        assertNull(secrets.get("service.spotify"))
        assertNull(core.status.value.spotify)
    }

    @Test
    fun connectChecksProfileAndStoresKey() = runBlocking<Unit> {
        val core = core()
        val account = core.connectSpotify("sp_dc=$spDc;")

        assertEquals("Tester", account.name)
        assertEquals("testuser", account.uid)
        assertEquals(true, account.premium)
        assertEquals("Tester", core.status.value.spotify?.name)
        val stored = SonarJson.decodeFromString(
            StoredService.serializer(SpotifyCreds.serializer()),
            assertNotNull(secrets.get("service.spotify")),
        )
        assertEquals(SpotifyCreds(spDc), stored.creds)
        assertEquals("Tester", stored.account.name)
        // токен запрошен с ключом в cookie, дальше — Bearer
        val tokenHit = hits.first { it.path == "/token" }
        assertEquals("sp_dc=$spDc", tokenHit.cookie)
        assertTrue(tokenHit.query.orEmpty().contains("totp="))
        assertTrue(hits.filter { it.path == "/gql" }.all { it.authorization == "Bearer BQtest" })
    }

    @Test
    fun connectWithAnonymousTokenKeepsNothing() = runBlocking<Unit> {
        tokenBody = { tokenJson(anonymous = true) }
        val core = core()

        val error = assertFailsWith<ServiceError> { core.connectSpotify(spDc) }

        assertEquals(Spotify.SP_DC_BAD, error.message)
        assertNull(secrets.get("service.spotify"))
        assertNull(core.status.value.spotify)
        assertEquals(0, gqlHits())
    }

    @Test
    fun connectWithoutKeyLookingValueAsksToPasteIt() = runBlocking<Unit> {
        val error = assertFailsWith<ServiceError> { core().connectSpotify("не ключ") }
        assertEquals(Spotify.PASTE_SP_DC, error.message)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun disconnectForgetsKeyAndStatus() = runBlocking<Unit> {
        val core = core()
        core.connectSpotify(spDc)
        assertNotNull(core.spotifyKeys())

        core.disconnectSpotify()

        assertNull(secrets.get("service.spotify"))
        assertNull(core.spotifyKeys())
        assertNull(core.status.value.spotify)
        assertEquals(Spotify.NOT_CONNECTED, assertFailsWith<ServiceError> { core.playlist("sppl:$id") }.message)
    }

    @Test
    fun storedKeyIsReadOnStartAndSharedWithTheServer() = runBlocking<Unit> {
        seedSpotify()
        val core = core()

        assertTrue(core.spotifyConnected())
        val keys = assertNotNull(core.spotifyKeys())
        assertEquals(mapOf("sp_dc" to spDc), keys.fields)
        assertEquals("Tester", keys.accountName)
        assertEquals("Tester", core.status.first { it.spotify != null }.spotify?.name)
        assertTrue(hits.isEmpty(), "чтение ключа без сети")
    }

    @Test
    fun brokenStoredEntryIsAsNotConnected() = runBlocking<Unit> {
        secrets.put("service.spotify", "{не json")
        assertFalse(core().spotifyConnected())
    }

    @Test
    fun credentialHostSharesSpotifyKeyWithTheServer() = runBlocking<Unit> {
        val core = core()
        val host = MusicCoreCredentialHost(core)
        assertTrue("spotify" in host.supported)

        host.apply("spotify", mapOf("sp_dc" to spDc))

        assertEquals("Tester", core.status.value.spotify?.name)
        val local = assertNotNull(host.snapshot()["spotify"])
        assertEquals(mapOf("sp_dc" to spDc), local.fields)
        assertEquals("Tester", local.name)

        host.forget("spotify")

        assertNull(core.status.value.spotify)
        assertNull(host.snapshot()["spotify"])
    }

    // Плейлисты, альбом, исполнитель

    @Test
    fun myPlaylistsListsLikesFirstThenAccountPlaylists() = runBlocking<Unit> {
        seedSpotify()
        val lists = core().myPlaylists().playlists.filter { it.ref.startsWith("sppl:") }

        assertEquals("sppl:likes", lists.first().ref)
        assertEquals("Любимые треки", lists.first().title)
        assertEquals(2, lists.size)
        assertTrue(lists[1].ref.startsWith("sppl:") && lists[1].title.isNotEmpty())
    }

    @Test
    fun myPlaylistsWithoutSpotifyHasNone() = runBlocking<Unit> {
        assertTrue(core().myPlaylists().playlists.none { it.ref.startsWith("sppl:") })
        assertEquals(0, gqlHits())
    }

    @Test
    fun likesOpenAsPlaylist() = runBlocking<Unit> {
        seedSpotify()
        val result = core().playlist("sppl:likes")

        assertEquals("sppl:likes", result.head.ref)
        assertEquals("Любимые треки", result.head.title)
        assertEquals(1, result.tracks.size)
        assertTrue(result.tracks.all { it.ref.startsWith("sp:") })
    }

    @Test
    fun playlistOpensWithTracks() = runBlocking<Unit> {
        seedSpotify()
        val result = core().playlist("sppl:$id")

        assertEquals("sppl:$id", result.head.ref)
        assertEquals(2, result.tracks.size)
        assertTrue(result.tracks.all { it.ref.startsWith("sp:") })
    }

    @Test
    fun albumAndArtistOpenByRef() = runBlocking<Unit> {
        seedSpotify()
        val core = core()

        val album = core.album("spalb:$id")
        assertEquals("The Marshall Mathers LP", album.album.title)
        assertEquals(3, album.tracks.size)

        val artist = core.artist("spa:$id")
        assertEquals("spa:7dGJo4pcD2V6oG8kP0tJRR", artist.artist.ref)
        assertEquals(2, artist.tracks.size)
        assertTrue(artist.albums.isNotEmpty())
    }

    @Test
    fun trackLinkOpensTrackCard() = runBlocking<Unit> {
        seedSpotify()
        val core = core()

        for (link in listOf("https://open.spotify.com/track/6gBFPUFcJLzWGx4lenP6h2?si=abc", "spotify:track:6gBFPUFcJLzWGx4lenP6h2")) {
            val found = assertIs<LinkItem.FoundTrack>(core.resolveLink(link), link)
            assertEquals("sp:6gBFPUFcJLzWGx4lenP6h2", found.track.ref)
            assertEquals("goosebumps", found.track.title)
            assertEquals("Travis Scott", found.track.artist)
            assertEquals("spalb:42WVQWuf1teDysXiOupIZt", found.track.album?.ref)
        }
        val query = hits.first { it.operation == "getTrack" }
        assertEquals("/gql", query.path)
    }

    @Test
    fun trackLinkWithoutSpotifyAsksToConnect() = runBlocking<Unit> {
        val error = assertFailsWith<ServiceError> { core().resolveLink("https://open.spotify.com/track/6gBFPUFcJLzWGx4lenP6h2") }
        assertEquals(Spotify.NOT_CONNECTED, error.message)
        assertEquals(0, gqlHits())
    }

    @Test
    fun trackNotFoundIsClearError() = runBlocking<Unit> {
        seedSpotify()
        val missing = """{"data":{"trackUnion":{"__typename":"NotFound"}}}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.encodedPath == "/gql") reply(200, missing) else reply(200, tokenJson())
        }
        val error = assertFailsWith<ServiceError> { core().resolveLink("spotify:track:6gBFPUFcJLzWGx4lenP6h2") }
        assertEquals(Spotify.TRACK_NOT_FOUND, error.message)
    }

    @Test
    fun foreignIdIsRejectedBeforeAnyRequest() = runBlocking<Unit> {
        seedSpotify()
        val core = core()
        for (bad in listOf("x", "../me", "${id}00", "a/b", "$id?x=1")) {
            assertEquals(Spotify.BAD_ID, assertFailsWith<ServiceError> { core.playlist("sppl:$bad") }.message, bad)
            assertEquals(Spotify.BAD_ID, assertFailsWith<ServiceError> { core.album("spalb:$bad") }.message, bad)
            assertEquals(Spotify.BAD_ID, assertFailsWith<ServiceError> { core.artist("spa:$bad") }.message, bad)
        }
        assertEquals(0, gqlHits())
        assertEquals(0, hits.count { it.path == "/token" })
    }

    @Test
    fun spotifyOwnSearchWorksWhenConnected() = runBlocking<Unit> {
        seedSpotify()
        val found = core().spotify.search("q", 5)
        assertEquals(2, found.size)
        assertTrue(found.all { it.ref.startsWith("sp:") })
    }

    @Test
    fun expiredHashIsRefreshedOnceThenReportedClearly() = runBlocking<Unit> {
        seedSpotify()
        val core = core()
        // веб-плеер недоступен (адрес-пустышка), сервер говорит 412 — ошибка понятная, не «непонятный ответ»
        val stale = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.encodedPath == "/gql") reply(412, """{"errors":[{"message":"PersistedQueryNotFound"}]}""") else reply(200, tokenJson())
        }
        server.dispatcher = stale

        val error = assertFailsWith<ServiceError> { core.spotify.search("q", 5) }

        assertEquals(Spotify.GQL_STALE, error.message)
    }

    // Воспроизведение: Spotify не играет сам

    @Test
    fun spotifyTrackStreamAsksForFallback() = runBlocking<Unit> {
        seedSpotify()
        val error = assertFailsWith<Unplayable> { core().stream("sp:$id") }
        assertEquals(FallbackReason.Premium, error.reason)
        assertEquals(Spotify.NEEDS_FALLBACK, error.message)
        assertTrue(hits.isEmpty(), "Spotify поток не запрашивает")
    }

    @Test
    fun spotifyTrackPlaysThroughSoundCloudWithLabel() = runBlocking<Unit> {
        val track = Track(ref = "sp:$id", title = "Song", artist = "A", durationMs = 100_000)
        val played = core().playable(track)

        val source = assertIs<StreamSource.Hls>(played.source)
        assertEquals("https://cdn.example/9.m3u8", source.url)
        assertTrue(source.quality.endsWith("SoundCloud"), source.quality)
        val via = assertNotNull(played.via)
        assertEquals(ServiceID.Sc, via.service)
        assertEquals(ServiceID.Sp, via.from)
        assertEquals("sc:9", via.ref)
    }

    @Test
    fun spotifyIsNotSearchedAsFallbackTarget() = runBlocking<Unit> {
        seedSpotify()
        assertFalse(core().canSearch(ServiceID.Sp))
    }
}
