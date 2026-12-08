package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineException
import com.folzy.sonar.core.net.OfflineFlag
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Interceptor
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Разбор ответов SoundCloud без сети — те же случаи, что `ProviderTests.swift` и Rust-тесты (`providers/soundcloud.rs`), плюс запросы на MockWebServer. */
class SoundCloudTest {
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

    private fun json(text: String): JsonElement = SonarJson.parseToJsonElement(text)

    private fun ok(body: String) = server.enqueue(MockResponse.Builder().body(body).build())

    private fun status(code: Int) = server.enqueue(MockResponse.Builder().code(code).body("{}").build())

    private fun api(clientId: String = "cid", token: String? = null) =
        SoundCloud(clientId, token, apiBase = server.url("/v2").toString().trimEnd('/'))

    private fun transcoding(proto: String, mime: String, preset: String, snipped: Boolean = false, url: String = "u-$proto-$preset") =
        """{"url": "$url", "preset": "$preset", "snipped": $snipped, "format": {"protocol": "$proto", "mime_type": "${mime.replace("\"", "\\\"")}"}}"""

    private fun trackWith(vararg transcodings: String) =
        json("""{"track_authorization": "auth-1", "media": {"transcodings": [${transcodings.joinToString(",")}]}}""")

    // Выбор потока

    @Test
    fun picksAacHlsAndSkipsDrmAndOpus() {
        val track = trackWith(
            transcoding("hls", "audio/mpeg", "mp3_1_0"),
            transcoding("progressive", "audio/mpeg", "mp3_1_0"),
            transcoding("ctr-encrypted-hls", "audio/mpeg", "mp3_1_0"),
            transcoding("hls", "audio/ogg; codecs=\"opus\"", "opus_0_0"),
            transcoding("hls", "audio/mp4; codecs=\"mp4a.40.2\"", "aac_160k"),
            transcoding("hls", "audio/mp4; codecs=\"mp4a.40.2\"", "aac_96k"),
        )
        val picked = assertNotNull(SoundCloud.pickTranscoding(track))
        assertEquals("aac_160k", picked["preset"].string)
        assertEquals("AAC 160", SoundCloud.qualityLabel(picked))
    }

    @Test
    fun snippedOnlyIfNothingElse() {
        val track = trackWith(
            transcoding("hls", "audio/mp4; codecs=\"mp4a.40.2\"", "aac_160k", snipped = true),
            transcoding("hls", "audio/mpeg", "mp3_1_0"),
        )
        val picked = assertNotNull(SoundCloud.pickTranscoding(track))
        assertEquals("mp3_1_0", picked["preset"].string)
        assertEquals("MP3 128", SoundCloud.qualityLabel(picked))
    }

    @Test
    fun progressiveMp3BeatsHlsMp3() {
        val track = trackWith(transcoding("hls", "audio/mpeg", "mp3_1_0"), transcoding("progressive", "audio/mpeg", "mp3_1_0"))
        assertEquals("progressive", SoundCloud.pickTranscoding(track)!!["format"]["protocol"].string)
        assertNull(SoundCloud.pickTranscoding(trackWith()))
    }

    @Test
    fun snippetDetection() {
        assertTrue(SoundCloud.isSnippet(json("""{"policy": "SNIP", "media": {"transcodings": []}}""")))
        val mp3 = """"format": {"protocol": "progressive", "mime_type": "audio/mpeg"}, "preset": "mp3_1_0""""
        assertTrue(SoundCloud.isSnippet(json("""{"policy": "ALLOW", "media": {"transcodings": [{$mp3, "snipped": true}]}}""")))
        assertFalse(SoundCloud.isSnippet(json("""{"policy": "ALLOW", "media": {"transcodings": [{$mp3, "snipped": false}]}}""")))
    }

    @Test
    fun pickProgressiveForDownload() {
        val track = json(
            """{"media": {"transcodings": [
              {"url": "hls", "preset": "aac_160k", "format": {"protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\""}},
              {"url": "snip", "preset": "mp3_1_0", "snipped": true, "format": {"protocol": "progressive", "mime_type": "audio/mpeg"}},
              {"url": "file", "preset": "mp3_1_0", "format": {"protocol": "progressive", "mime_type": "audio/mpeg"}}
            ]}}""",
        )
        assertEquals("file", SoundCloud.pickProgressive(track)?.get("url")?.string)
        val onlyHls = json("""{"media": {"transcodings": [{"url": "hls", "format": {"protocol": "hls", "mime_type": "audio/mpeg"}}]}}""")
        assertNull(SoundCloud.pickProgressive(onlyHls), "только HLS — скачать нельзя")
    }

    // client_id

    @Test
    fun findsScriptsAndClientId() {
        val html = """
            <script crossorigin src="https://a-v2.sndcdn.com/assets/0-a.js"></script>
              <link href="https://a-v2.sndcdn.com/assets/x.css"><script src="https://a-v2.sndcdn.com/assets/49-b.js"></script>
        """.trimIndent()
        assertEquals(listOf("https://a-v2.sndcdn.com/assets/0-a.js", "https://a-v2.sndcdn.com/assets/49-b.js"), SoundCloud.scriptUrls(html))
        val js = """a={client_id:"short"},b={client_id:"AbCdEfGhIjKlMnOpQrStUvWxYz012345",env:"production"}"""
        assertEquals("AbCdEfGhIjKlMnOpQrStUvWxYz012345", SoundCloud.findClientId(js))
        assertNull(SoundCloud.findClientId("client_id:\"short\""))
        assertEquals("AbCdEfGhIjKlMnOpQrStUvWxYz012345", SoundCloud.findClientId("""x={client_id="AbCdEfGhIjKlMnOpQrStUvWxYz012345"}"""))
    }

    /** С мобильным агентом soundcloud.com отдаёт m.soundcloud.com без скриптов — client_id ищем десктопным. */
    @Test
    fun clientIdUsesDesktopAgent() {
        assertFalse(SoundCloud.CLIENT_ID_AGENT.contains("Android"))
        assertFalse(SoundCloud.CLIENT_ID_AGENT.contains("Mobile"))
    }

    @Test
    fun publicClientIdWalksScriptsFromTheEnd() = runBlocking {
        // адреса скриптов в HTML — боевые, подменяем хост на тестовый сервер
        val toServer = Interceptor { chain ->
            val url = chain.request().url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
            chain.proceed(chain.request().newBuilder().url(url).build())
        }
        val client = Http.client.newBuilder().addInterceptor(toServer).build()
        ok("""<script src="https://a-v2.sndcdn.com/assets/0-a.js"></script><script src="https://a-v2.sndcdn.com/assets/49-b.js"></script>""")
        ok("""var nothing = 1""") // 49-b.js — без client_id
        ok("""x={client_id:"AbCdEfGhIjKlMnOpQrStUvWxYz012345"}""") // 0-a.js

        val id = SoundCloud.publicClientId(site = "https://soundcloud.com/", client = client)

        assertEquals("AbCdEfGhIjKlMnOpQrStUvWxYz012345", id)
        val page = server.takeRequest()
        assertEquals(SoundCloud.CLIENT_ID_AGENT, page.headers["User-Agent"])
        assertEquals("/assets/49-b.js", server.takeRequest().url.encodedPath)
        assertEquals("/assets/0-a.js", server.takeRequest().url.encodedPath)
    }

    @Test
    fun publicClientIdNotFoundIsServiceError() = runBlocking {
        ok("<html>без скриптов</html>")
        val error = assertFailsWith<ServiceError> { SoundCloud.publicClientId(site = server.url("/").toString()) }
        assertTrue(error.message.startsWith("SoundCloud: не нашёл client_id"))
    }

    // Разбор JSON

    @Test
    fun playlistToAlbumAndPhantom() {
        val playlist = json(
            """{"id": 77, "title": "suffocate reality", "track_count": 9, "release_date": "2024-03-01T00:00:00Z",
             "artwork_url": null, "tracks": [{"id": 1, "artwork_url": "https://i1.sndcdn.com/a-large.jpg"}],
             "user": {"id": 5, "username": "extra"}, "permalink_url": "https://soundcloud.com/extra/sets/s"}""",
        )
        val album = assertNotNull(SoundCloud.parseAlbum(playlist))
        assertEquals("scalb:77", album.ref)
        assertEquals(2024, album.year)
        assertEquals("2024-03-01", album.released)
        assertEquals("https://i1.sndcdn.com/a-t500x500.jpg", album.coverUrl)
        assertEquals("sca:5", album.artists.first().ref)
        val phantom = assertNotNull(SoundCloud.parsePlaylist(playlist))
        assertEquals("scpl:77", phantom.ref)
        assertEquals("extra", phantom.owner)
        assertEquals(9, phantom.trackCount)
    }

    @Test
    fun albumWithoutDateHasNoYear() {
        val album = assertNotNull(SoundCloud.parseAlbum(json("""{"id": 1, "title": "t", "user": {}}""")))
        assertNull(album.year)
        assertNull(album.released)
        assertTrue(album.artists.isEmpty())
        assertNull(SoundCloud.parseAlbum(json("""{"title": "нет id"}""")))
    }

    @Test
    fun artistParsing() {
        val artist = assertNotNull(
            SoundCloud.parseArtist(json("""{"id": 5, "username": "extra", "avatar_url": "https://i1.sndcdn.com/av-large.jpg", "followers_count": 1200, "permalink_url": "https://soundcloud.com/extra"}""")),
        )
        assertEquals("sca:5", artist.ref)
        assertEquals("https://i1.sndcdn.com/av-t500x500.jpg", artist.avatarUrl)
        assertEquals(1200, artist.followers)
        assertNull(SoundCloud.parseArtist(json("""{"id": 5}""")))
    }

    @Test
    fun repostsKeepOnlyTracksOnce() {
        val page = json(
            """{"collection": [
                {"type": "track-repost", "track": {"id": 1, "title": "секундант"}},
                {"type": "playlist-repost", "playlist": {"id": 9}, "track": {"id": 9}},
                {"type": "track-repost", "track": {"id": 2, "title": "330"}},
                {"type": "track-repost", "track": {"id": 1, "title": "секундант"}},
                {"type": "track-repost", "track": null},
                {"track": {"id": 3, "title": "high"}}
            ]}""",
        )
        assertEquals(listOf(1, 2, 3), SoundCloud.repostTracks(page).mapNotNull { it["id"].int })
        assertTrue(SoundCloud.repostTracks(json("{}")).isEmpty())
    }

    @Test
    fun trackParsing() {
        val track = assertNotNull(
            SoundCloud.parseTrack(
                json(
                    """{"id": 2296053116, "title": "море стало моим домом.", "duration": 123000, "genre": "Hip-hop", "tag_list": "Rap Sad",
                     "artwork_url": "https://i1.sndcdn.com/artworks-x-large.jpg", "permalink_url": "https://soundcloud.com/o/m",
                     "policy": "ALLOW", "playback_count": 42, "user": {"id": 5, "username": "одиссея", "avatar_url": "a"}}""",
                ),
            ),
        )
        assertEquals("sc:2296053116", track.ref)
        assertEquals("https://i1.sndcdn.com/artworks-x-t500x500.jpg", track.coverUrl)
        assertEquals("sca:5", track.artists.first().ref)
        assertEquals("одиссея", track.artist)
        assertEquals(123_000, track.durationMs)
        assertEquals(42, track.plays)
        assertEquals("hip-hop rap sad", track.tags)
        assertTrue(track.available)
        assertFalse(assertNotNull(SoundCloud.parseTrack(json("""{"id": 1, "title": "t", "policy": "BLOCK", "user": {}}"""))).available)
    }

    @Test
    fun trackIdAboveInt32IsKept() {
        val track = assertNotNull(SoundCloud.parseTrack(json("""{"id": 3000000000, "title": "t", "user": {"id": 4000000000, "username": "u"}}""")))
        assertEquals("sc:3000000000", track.ref)
        assertEquals("sca:4000000000", track.artists.first().ref)
    }

    @Test
    fun trackFullDurationWinsAndAvatarIsCoverFallback() {
        val track = assertNotNull(
            SoundCloud.parseTrack(json("""{"id": 1, "title": "t", "duration": 30000, "full_duration": 200000, "user": {"avatar_url": "https://x/a-large.jpg"}}""")),
        )
        assertEquals(200_000, track.durationMs)
        assertEquals("https://x/a-t500x500.jpg", track.coverUrl)
        assertEquals("sca:0", track.artists.first().ref)
        assertNull(SoundCloud.parseTrack(json("""{"id": 1}""")))
    }

    @Test
    fun releaseDateFallbackOrder() {
        assertEquals("2024-03-01", SoundCloud.releaseDate(json("""{"release_date": "2024-03-01T00:00:00Z", "created_at": "2020-01-01T00:00:00Z"}""")))
        assertEquals("2021-05-06", SoundCloud.releaseDate(json("""{"display_date": "2021-05-06T10:00:00Z"}""")))
        assertNull(SoundCloud.releaseDate(json("{}")))
    }

    // Запросы

    @Test
    fun searchSendsKeysAndParsesHits() = runBlocking {
        ok("""{"collection": [{"id": 1, "title": "a", "user": {"id": 2, "username": "u"}}, {"id": 3}]}""")

        val hits = api("cid", "tok").search("a+b я", 5)

        assertEquals(listOf("sc:1"), hits.map { it.track.ref })
        assertEquals(1, hits.first().json["id"].int)
        val request = server.takeRequest()
        assertEquals("/v2/search/tracks", request.url.encodedPath)
        assertEquals("cid", request.url.queryParameter("client_id"))
        assertEquals("a+b я", request.url.queryParameter("q"))
        assertEquals("5", request.url.queryParameter("limit"))
        assertEquals("OAuth tok", request.headers["Authorization"])
        assertEquals(Http.BROWSER_AGENT, request.headers["User-Agent"])
    }

    @Test
    fun noTokenMeansNoAuthorizationHeader() = runBlocking {
        ok("""{"collection": []}""")
        api("cid", "").search("q", 1)
        assertNull(server.takeRequest().headers["Authorization"])
    }

    @Test
    fun accountWithTokenReadsProfileWithoutTokenProbesSearch() = runBlocking {
        ok("""{"id": 99, "username": "me", "avatar_url": "av"}""")
        val account = api("cid", "tok").account()
        assertEquals(ServiceAccount(name = "me", avatarUrl = "av", uid = "99"), account)
        assertEquals("/v2/me", server.takeRequest().url.encodedPath)

        ok("""{"collection": []}""")
        assertEquals(ServiceAccount(), api("cid").account())
        val probe = server.takeRequest()
        assertEquals("/v2/search/tracks", probe.url.encodedPath)
        assertEquals("1", probe.url.queryParameter("limit"))
    }

    @Test
    fun unauthorizedBecomesAuthServiceError() = runBlocking {
        status(401)
        val error = assertFailsWith<ServiceError> { api().search("q", 1) }
        assertEquals("SoundCloud: токен не подошёл или устарел (HTTP 401)", error.message)
        assertTrue(SoundCloudRepair.isAuthError(error))
    }

    @Test
    fun deletedTrackSaysPossiblyCopyright() = runBlocking {
        status(404)
        val error = assertFailsWith<ServiceError> { api().trackJson("1") }
        assertEquals("SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)", error.message)
    }

    @Test
    fun resolve404MeansLinkNotFoundNotDeleted() = runBlocking {
        status(404)
        val error = assertFailsWith<ServiceError> { api().resolve("https://soundcloud.com/x/y") }
        assertEquals("SoundCloud: по ссылке ничего не нашлось", error.message)
        status(401)
        assertTrue(SoundCloudRepair.isAuthError(assertFailsWith<ServiceError> { api().resolve("u") }))
    }

    @Test
    fun offlineNeverReachesTheNetwork() = runBlocking {
        OfflineFlag.set(true)
        assertFailsWith<OfflineException> { api().search("q", 1) }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun searchMoreSurvivesOneFailedTab() = runBlocking {
        // порядок ответов не гарантирован — отвечаем по пути
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/v2/search/users" -> MockResponse.Builder().body("""{"collection": [{"id": 5, "username": "extra"}]}""").build()
                "/v2/search/albums" -> MockResponse.Builder().code(500).build()
                else -> MockResponse.Builder().body("""{"collection": [{"id": 8, "title": "pl", "user": {"username": "o"}}]}""").build()
            }
        }

        val more = api().searchMore("q", 10)

        assertEquals(listOf("sca:5"), more.artists.map { it.ref })
        assertTrue(more.albums.isEmpty())
        assertEquals(listOf("scpl:8"), more.playlists.map { it.ref })
    }

    @Test
    fun playlistFillsStubTracksInOrder() = runBlocking {
        ok("""{"id": 1, "title": "pl", "tracks": [{"id": 10, "title": "full"}, {"id": 11}, {"id": 12}]}""")
        ok("""[{"id": 12, "title": "c"}, {"id": 11, "title": "b"}]""")

        val page = api().playlist("1")

        assertEquals(listOf(10L, 11L, 12L), page.tracks.map { it["id"].long })
        assertEquals(listOf("full", "b", "c"), page.tracks.map { it["title"].string })
        assertEquals("full", server.takeRequest().url.queryParameter("representation"))
        val stubs = server.takeRequest()
        assertEquals("/v2/tracks", stubs.url.encodedPath)
        assertEquals("11,12", stubs.url.queryParameter("ids"))
    }

    @Test
    fun playlistDropsStubsThatCouldNotBeFetched() = runBlocking {
        ok("""{"id": 1, "tracks": [{"id": 10, "title": "full"}, {"id": 11}]}""")
        ok("[]")
        assertEquals(listOf(10L), api().playlist("1").tracks.map { it["id"].long })
    }

    @Test
    fun tracksJsonSplitsBy50() = runBlocking {
        ok("""[{"id": 1}]""")
        ok("""[{"id": 2}]""")

        val out = api().tracksJson((1..51).map { it.toString() })

        assertEquals(listOf(1, 2), out.map { it["id"].int })
        assertEquals(50, server.takeRequest().url.queryParameter("ids")!!.split(",").size)
        assertEquals("51", server.takeRequest().url.queryParameter("ids"))
    }

    @Test
    fun userLikesFollowNextHrefAndCutToMax() = runBlocking {
        val next = server.url("/v2/next-page").toString()
        ok("""{"collection": [{"track": {"id": 1}}, {"track": null}, {"track": {"id": 2}}], "next_href": "$next"}""")
        ok("""{"collection": [{"track": {"id": 3}}, {"track": {"id": 4}}]}""")

        val likes = api().userLikes("42", max = 3)

        assertEquals(listOf(1, 2, 3), likes.map { it["id"].int })
        val first = server.takeRequest()
        assertEquals("/v2/users/42/track_likes", first.url.encodedPath)
        assertEquals("200", first.url.queryParameter("limit"))
        assertEquals("/v2/next-page", server.takeRequest().url.encodedPath)
    }

    @Test
    fun allUserTracksStopsWhenMaxReached() = runBlocking {
        val next = server.url("/v2/next-page").toString()
        ok("""{"collection": [{"id": 1}, {"id": 2}], "next_href": "$next"}""")

        val out = api().allUserTracks("7", max = 2)

        assertEquals(listOf(1, 2), out.map { it["id"].int })
        assertEquals(1, server.requestCount)
    }

    // Поток

    @Test
    fun streamProgressiveIsFileHlsIsHls() = runBlocking {
        val file = server.url("/v2/media/file").toString()
        val hls = server.url("/v2/media/hls").toString()
        val track = trackWith(
            transcoding("hls", "audio/mp4; codecs=\"mp4a.40.2\"", "aac_160k", url = hls),
            transcoding("progressive", "audio/mpeg", "mp3_1_0", url = file),
        )
        ok("""{"url": "https://cf-media.sndcdn.com/a.mp3"}""")
        val source = api("cid", "tok").stream(track, SoundCloud.pickProgressive(track)!!)
        assertEquals(StreamSource.File("https://cf-media.sndcdn.com/a.mp3", "MP3 128"), source)
        val request = server.takeRequest()
        assertEquals("/v2/media/file", request.url.encodedPath)
        assertEquals("auth-1", request.url.queryParameter("track_authorization"))
        assertEquals("cid", request.url.queryParameter("client_id"))

        ok("""{"url": "https://cf-hls-media.sndcdn.com/playlist.m3u8"}""")
        val best = api().stream(track)
        assertEquals(StreamSource.Hls("https://cf-hls-media.sndcdn.com/playlist.m3u8", "AAC 160"), best)
        assertEquals("/v2/media/hls", server.takeRequest().url.encodedPath)
    }

    @Test
    fun streamWithoutTranscodingIsUnplayableUnavailable() = runBlocking {
        val error = assertFailsWith<Unplayable> { api().stream(trackWith()) }
        assertEquals(FallbackReason.Unavailable, error.reason)
        assertEquals("SoundCloud: у трека нет доступного потока", error.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun streamWithoutLinkInAnswerIsServiceError() = runBlocking {
        ok("""{"nope": 1}""")
        val track = trackWith(transcoding("hls", "audio/mpeg", "mp3_1_0", url = server.url("/v2/media/x").toString()))
        val error = assertFailsWith<ServiceError> { api().stream(track) }
        assertEquals("SoundCloud: поток без ссылки", error.message)
        val noUrl = json("""{"media": {"transcodings": [{"format": {"protocol": "hls", "mime_type": "audio/mpeg"}}]}}""")
        assertEquals("SoundCloud: пустая ссылка потока", assertFailsWith<ServiceError> { api().stream(noUrl) }.message)
    }
}
