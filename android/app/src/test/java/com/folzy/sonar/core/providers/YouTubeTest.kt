package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.OfflineException
import com.folzy.sonar.core.net.OfflineFlag
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Клиент YouTube Music на MockWebServer: подпись cookie, тела и заголовки запросов, страницы с продолжениями, поток.
 * Разбор самих ответов — `YouTubeParseTest`. Те же случаи, что `YouTubeTests.swift` / `youtube/mod.rs`.
 */
class YouTubeTest {
    private class Hit(val path: String, val headers: Map<String, String>, val body: JsonElement)

    private lateinit var server: MockWebServer
    private val hits = CopyOnWriteArrayList<Hit>()

    @Volatile
    private var handler: (Hit) -> MockResponse = { reply(404, "{}") }

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val headers = request.headers.names().associate { it.lowercase() to request.headers[it].orEmpty() }
                    val body = runCatching { SonarJson.parseToJsonElement(request.body?.utf8().orEmpty()) }
                        .getOrDefault(kotlinx.serialization.json.JsonNull)
                    val hit = Hit(request.url.encodedPath, headers, body)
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

    private fun youTube(creds: YouTubeCreds? = null) =
        YouTube(creds, apiBase = base("/yt"), playerUrl = base("/ytp"), nowSeconds = { 1_700_000_000L })

    private val signedIn = YouTubeCreds("HSID=a; SAPISID=abcSAPISID")

    // region Запросы

    @Test
    fun searchSendsGuestRequestWithoutAuthorization() = runBlocking<Unit> {
        handler = { reply(200, fixture("search_songs")) }

        val tracks = youTube().search("peep", 2)

        assertEquals(2, tracks.size)
        val hit = hits.single()
        assertEquals("/yt/search", hit.path)
        assertNull(hit.headers["authorization"])
        assertNull(hit.headers["cookie"])
        assertEquals("https://music.youtube.com", hit.headers["origin"])
        assertEquals("peep", hit.body["query"].string)
        assertEquals(YouTube.SEARCH_SONGS, hit.body["params"].string)
        assertEquals("WEB_REMIX", hit.body["context"]["client"]["clientName"].string)
    }

    @Test
    fun signedInRequestCarriesCookieAndSapisidHash() = runBlocking<Unit> {
        handler = { reply(200, fixture("search_songs")) }

        youTube(signedIn).search("q", 5)

        val headers = hits.single().headers
        assertEquals("HSID=a; SAPISID=abcSAPISID", headers["cookie"])
        assertEquals(YouTubeAuth.sapisidHash("abcSAPISID", 1_700_000_000L), headers["authorization"])
        assertEquals("https://music.youtube.com", headers["x-origin"])
        assertEquals("0", headers["x-goog-authuser"])
    }

    @Test
    fun cookieWithoutSapisidIsAnErrorBeforeAnyRequest() = runBlocking<Unit> {
        val error = assertFailsWith<ServiceError> { youTube(YouTubeCreds("SID=1")).search("q", 5) }

        assertEquals("YouTube Music: в cookie нет SAPISID — войди заново", error.message)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun searchMoreAsksThreeFilters() = runBlocking<Unit> {
        handler = { hit ->
            when (hit.body["params"].string) {
                YouTube.SEARCH_ARTISTS -> reply(200, fixture("search_artists"))
                YouTube.SEARCH_ALBUMS -> reply(200, fixture("search_albums"))
                YouTube.SEARCH_PLAYLISTS -> reply(200, fixture("search_playlists"))
                else -> reply(404, "{}")
            }
        }

        val more = youTube().searchMore("peep", 2)

        assertEquals(3, hits.size)
        assertEquals(2, more.artists.size)
        assertEquals(2, more.albums.size)
        assertEquals(2, more.playlists.size)
        assertTrue(more.tracks.isEmpty())
    }

    @Test
    fun artistAndAlbumPagesUseBrowse() = runBlocking<Unit> {
        handler = { hit ->
            when (hit.body["browseId"].string) {
                "UCxcyWcW0kZFGRyetDHr3UuA" -> reply(200, fixture("artist"))
                "MPREb_onqktzsmdxw" -> reply(200, fixture("album"))
                else -> reply(404, "{}")
            }
        }

        assertEquals("LiL PEEP", youTube().artist("UCxcyWcW0kZFGRyetDHr3UuA").artist.name)
        assertEquals("The Way I See Things", youTube().album("MPREb_onqktzsmdxw").album.title)
        assertTrue(hits.all { it.path == "/yt/browse" })
    }

    @Test
    fun brokenIdsNeverReachTheNetwork() = runBlocking<Unit> {
        val client = youTube()

        assertEquals("YouTube Music: неверная ссылка", assertFailsWith<ServiceError> { client.artist("UC/../x") }.message)
        assertEquals("YouTube Music: неверная ссылка", assertFailsWith<ServiceError> { client.album("a b") }.message)
        assertEquals("YouTube Music: неверная ссылка", assertFailsWith<ServiceError> { client.playlist("PL?x", 10) }.message)
        assertEquals("YouTube Music: неверный id трека", assertFailsWith<ServiceError> { client.similar("short") }.message)
        assertEquals("YouTube Music: неверный id трека", assertFailsWith<ServiceError> { client.player("x/y", "v") }.message)
        assertEquals("YouTube Music: неверный id трека", assertFailsWith<ServiceError> { client.stream("../etc", "v", true) }.message)
        assertTrue(hits.isEmpty())
    }

    @Test
    fun playlistFollowsContinuationsUpToMax() = runBlocking<Unit> {
        handler = { hit ->
            if (hit.body["continuation"].string != null) reply(200, fixture("playlist_cont")) else reply(200, fixture("playlist"))
        }

        val all = youTube().playlist("PLwNv9Hhd8gZjNoQdpd2kBa3fwXNeJjzDX", 100)
        assertEquals("500 Greatest Love Songs Of All Time", all.head.title)
        assertEquals(500, all.head.trackCount)
        assertTrue(all.tracks.size > 3)
        assertEquals("VLPLwNv9Hhd8gZjNoQdpd2kBa3fwXNeJjzDX", hits.first().body["browseId"].string)

        hits.clear()
        val cut = youTube().playlist("PLwNv9Hhd8gZjNoQdpd2kBa3fwXNeJjzDX", 4)
        assertEquals(4, cut.tracks.size)
    }

    @Test
    fun likesPlaylistUsesLmAndOwnTitle() = runBlocking<Unit> {
        handler = { reply(200, fixture("playlist")) }

        val likes = youTube(signedIn).playlist("likes", 3)

        assertEquals("VLLM", hits.first().body["browseId"].string)
        assertEquals(YouTube.LIKES_TITLE, likes.head.title)
        assertEquals(500, likes.head.trackCount)
        assertEquals(3, likes.tracks.size)
    }

    @Test
    fun similarAsksRadioQueue() = runBlocking<Unit> {
        handler = { reply(200, fixture("next")) }

        val tracks = youTube().similar("q7mwXbOw58g")

        val hit = hits.single()
        assertEquals("/yt/next", hit.path)
        assertEquals("RDAMVM" + "q7mwXbOw58g", hit.body["playlistId"].string)
        assertEquals("q7mwXbOw58g", hit.body["videoId"].string)
        assertEquals("yt:8aaoYbPXOPs", tracks.first().ref)
    }

    @Test
    fun accountNeedsLoginAndReadsMenu() = runBlocking<Unit> {
        assertEquals("YouTube Music не подключён", assertFailsWith<ServiceError> { youTube().account() }.message)
        handler = {
            reply(
                200,
                """{"actions": [{"openPopupAction": {"popup": {"multiPageMenuRenderer": {"header": {"activeAccountHeaderRenderer": {
                    "accountName": {"runs": [{"text": "Folzy"}]}}}}}}}]}""",
            )
        }

        val account = youTube(signedIn).account()

        assertEquals("Folzy", account.name)
        assertEquals("/yt/account/account_menu", hits.single().path)
    }

    @Test
    fun httpErrorsBecomeServiceErrorsWithServiceName() = runBlocking<Unit> {
        handler = { reply(403, "{}") }

        val error = assertFailsWith<ServiceError> { youTube(signedIn).search("q", 5) }

        assertTrue(error.message.orEmpty().startsWith("YouTube Music"), error.message)
        assertTrue(error.message.orEmpty().contains("403"), error.message)
    }

    @Test
    fun offlineGuardStopsRequests() {
        OfflineFlag.set(true)

        assertFailsWith<OfflineException> { runBlocking { youTube().search("q", 5) } }

        assertEquals(0, server.requestCount)
    }

    // endregion

    // region Поток

    @Test
    fun playerUsesVisionOsClientWithVisitor() = runBlocking<Unit> {
        handler = { reply(200, fixture("player_ios")) }

        youTube(signedIn).player("dQw4w9WgXcQ", "VISITOR")

        val hit = hits.single()
        assertEquals("/ytp", hit.path)
        assertEquals("VISIONOS", hit.body["context"]["client"]["clientName"].string)
        assertEquals("VISITOR", hit.body["context"]["client"]["visitorData"].string)
        assertEquals("dQw4w9WgXcQ", hit.body["videoId"].string)
        assertEquals("VISITOR", hit.headers["x-goog-visitor-id"])
        assertEquals("101", hit.headers["x-youtube-client-name"])
        assertNull(hit.headers["authorization"], "клиент VISIONOS подпись cookie не принимает")
        assertNull(hit.headers["cookie"])
    }

    @Test
    fun streamPicksAacAndLabelsQuality() = runBlocking<Unit> {
        handler = { reply(200, fixture("player_ios")) }

        val source = youTube().stream("dQw4w9WgXcQ", "V", true)

        val file = assertIs<StreamSource.File>(source)
        assertEquals("AAC 128", file.quality)
        assertTrue(file.url.startsWith("http"))
    }

    @Test
    fun streamWithoutAacIsAnError() = runBlocking<Unit> {
        handler = {
            reply(
                200,
                """{"playabilityStatus": {"status": "OK"}, "streamingData": {"adaptiveFormats": [
                    {"itag": 251, "url": "https://a.googlevideo.com/x", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 160000}]}}""",
            )
        }

        val error = assertFailsWith<ServiceError> { youTube().stream("dQw4w9WgXcQ", "V", true) }

        assertEquals("YouTube Music: у трека нет аудио AAC", error.message)
    }

    @Test
    fun visitorDataComesFromHomeBrowse() = runBlocking<Unit> {
        handler = { reply(200, """{"responseContext": {"visitorData": "CgtWSVNJVE9S"}}""") }

        assertEquals("CgtWSVNJVE9S", YouTube.visitorData(base("/yt")))

        assertEquals("FEmusic_home", hits.single().body["browseId"].string)
        assertEquals("/yt/browse", hits.single().path)
    }

    @Test
    fun visitorDataMissingIsAnError() = runBlocking<Unit> {
        handler = { reply(200, """{"responseContext": {}}""") }

        assertEquals("YouTube Music: не выдал visitorData", assertFailsWith<ServiceError> { YouTube.visitorData(base("/yt")) }.message)
    }

    // endregion

    // region Вход по cookie

    @Test
    fun cookieValueAndSapisid() {
        val cookie = "HSID=a; SAPISID=abcSAPISID; __Secure-3PAPISID=other"
        assertEquals("a", YouTubeAuth.cookieValue(cookie, "HSID"))
        assertNull(YouTubeAuth.cookieValue(cookie, "SID"))
        assertEquals("abcSAPISID", YouTubeAuth.sapisid(cookie))
        assertEquals("x", YouTubeAuth.sapisid("__Secure-3PAPISID=x; SID=1"))
        assertNull(YouTubeAuth.sapisid("SAPISID=; SID=1"))
    }

    @Test
    fun sapisidHashMatchesIosAndRust() {
        assertEquals(
            "SAPISIDHASH 1700000000_958be2d45afc2262a8777d73de623e5ba13eed75",
            YouTubeAuth.sapisidHash("abcSAPISID", 1_700_000_000L),
        )
    }

    @Test
    fun normalizeCookieAcceptsHeaderAndHidesSecret() {
        assertEquals("SID=1; SAPISID=x; HSID=2", YouTubeAuth.normalize("Cookie: SID=1;  SAPISID=x ;\n\nHSID=2;;"))
        assertEquals("SAPISID=y", YouTubeAuth.normalize("  cookie: =bad; SAPISID=y "))
        assertEquals("Вставь cookie YouTube Music", assertFailsWith<ServiceError> { YouTubeAuth.normalize("   ") }.message)
        val noSapisid = assertFailsWith<ServiceError> { YouTubeAuth.normalize("SID=secret-value") }
        assertFalse(noSapisid.message.orEmpty().contains("secret-value"))
        assertFalse(YouTubeCreds("SAPISID=secret-value").toString().contains("secret-value"))
    }

    @Test
    fun cookieHeaderFromLoginWindow() {
        assertEquals("SID=1; SAPISID=a", YouTubeAuth.cookieHeader(listOf("SID" to "1", "SAPISID" to "a", "" to "x", "HSID" to "")))
        assertEquals("__Secure-3PAPISID=b", YouTubeAuth.cookieHeader(listOf("__Secure-3PAPISID" to "b")))
        assertNull(YouTubeAuth.cookieHeader(listOf("SID" to "1", "VISITOR_INFO1_LIVE" to "v")))
        assertNull(YouTubeAuth.cookieHeader(emptyList()))
        assertTrue(YouTubeAuth.LOGIN_URL.startsWith("https://accounts.google.com/"))
        assertTrue(YouTubeAuth.LOGIN_URL.contains("music.youtube.com"))
    }

    @Test
    fun playerBodyShape() {
        val body: JsonElement = YouTube.playerBody("abc", "vd")
        assertEquals("abc", body["videoId"].string)
        assertEquals("VISIONOS", body["context"]["client"]["clientName"].string)
        assertEquals("vd", body["context"]["client"]["visitorData"].string)
        assertNotNull(body["contentCheckOk"])
    }

    // endregion
}
