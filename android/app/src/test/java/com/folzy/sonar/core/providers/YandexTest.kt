package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.net.OfflineException
import com.folzy.sonar.core.net.OfflineFlag
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

class YandexTest {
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

    private fun yandex(token: String = "y0_tok") =
        Yandex(token, baseUrl = server.url("/").toString().trimEnd('/'), nowSeconds = { 1_700_000_000L })

    private fun enqueue(body: String, code: Int = 200) = server.enqueue(MockResponse.Builder().code(code).body(body).build())

    private fun result(body: String) = enqueue("""{"result": $body}""")

    private val xml =
        "<?xml version=\"1.0\"?><download-info><host>s1.storage.yandex.net</host><path>/rmusic/abc</path><ts>0005f</ts><region>-1</region><s>deadbeef</s></download-info>"
    private val link = "https://s1.storage.yandex.net/get-mp3/95cd5ceba72fed3875fc62d06e9a219e/0005f/rmusic/abc"

    // region Разбор

    @Test
    fun signedLinkMatchesIos() {
        // md5(SALT + "rmusic/abc" + "deadbeef") — посчитано отдельно, то же число в ProviderTests.swift
        assertEquals(link, Yandex.signedLink(xml))
        assertNull(Yandex.signedLink("<host>x</host>"))
        assertNull(Yandex.signedLink("<host>x</host><path></path><ts>1</ts><s>2</s>"))
    }

    @Test
    fun fileInfoSignMatchesIos() {
        // base64(HMAC-SHA256) без последнего символа — посчитано отдельно (python hmac), то же в ProviderTests.swift
        assertEquals(
            "eNqHRjJGHXTKYjEuBH12k8P+/NJNzMddvv9Is4ieE6I",
            Yandex.fileInfoSign("1700000000", "123", "lossless", "flac,flac-mp4,aac,he-aac,mp3", "raw"),
        )
    }

    @Test
    fun picksBestMp3UnderCap() {
        val infos = json("""[{"codec": "mp3", "bitrateInKbps": 320}, {"codec": "mp3", "bitrateInKbps": 192}, {"codec": "aac", "bitrateInKbps": 256}, {"codec": "mp3", "bitrateInKbps": 128}]""")
        assertEquals(320, Yandex.pickMp3(infos, 320)?.get("bitrateInKbps")?.int)
        assertEquals(192, Yandex.pickMp3(infos, 256)?.get("bitrateInKbps")?.int)
        assertEquals(128, Yandex.pickMp3(infos, 64)?.get("bitrateInKbps")?.int)
        assertNull(Yandex.pickMp3(json("""[{"codec": "aac", "bitrateInKbps": 256}]"""), 320))
    }

    @Test
    fun prefersFullTrackOverPreview() {
        val infos = json("""[{"codec": "mp3", "bitrateInKbps": 320, "preview": true}, {"codec": "mp3", "bitrateInKbps": 192}]""")
        assertEquals(192, Yandex.pickMp3(infos, 320)?.get("bitrateInKbps")?.int)
        val onlyPreview = json("""[{"codec": "mp3", "bitrateInKbps": 128, "preview": true}]""")
        assertTrue(Yandex.isPreview(assertNotNull(Yandex.pickMp3(onlyPreview, 320))))
    }

    @Test
    fun parsesTrack() {
        val track = assertNotNull(
            Yandex.parseTrack(
                json(
                    """
                    {"id": "123", "title": "Benz Truck", "version": "Remix", "durationMs": 160000,
                     "coverUri": "avatars.yandex.net/get-music-content/1/%%", "available": true, "contentWarning": "explicit",
                     "artists": [{"id": 7, "name": "Lil Peep"}], "albums": [{"id": 99, "title": "Come Over", "genre": "Rap"}]}
                    """,
                ),
            ),
        )
        assertEquals("ym:123", track.ref)
        assertEquals("Benz Truck (Remix)", track.title)
        assertEquals("Lil Peep", track.artist)
        assertEquals("yma:7", track.artists.first().ref)
        assertEquals(160_000, track.durationMs)
        assertEquals("https://avatars.yandex.net/get-music-content/1/400x400", track.coverUrl)
        assertEquals("https://music.yandex.ru/album/99/track/123", track.url)
        assertEquals("ymalb:99", track.album?.ref)
        assertEquals("Come Over", track.album?.title)
        assertTrue(track.explicit)
        assertTrue(track.available)
        assertEquals("rap", track.tags)
    }

    @Test
    fun trackWithoutAlbumAndWithMissingFields() {
        val track = assertNotNull(Yandex.parseTrack(json("""{"id": 6, "title": "Q", "artists": [{"id": 1, "name": " A "}, {"id": 2}]}""")))
        assertEquals("https://music.yandex.ru/track/6", track.url)
        assertNull(track.album)
        assertEquals("A", track.artist)
        assertEquals(1, track.artists.size, "исполнитель без имени пропускается")
        assertTrue(track.available, "нет поля — доступен")
        assertEquals(0, track.durationMs)
        assertNull(Yandex.parseTrack(json("""{"id": 1}""")))
        assertNull(Yandex.parseTrack(json("""{"title": "no id"}""")))
        assertFalse(assertNotNull(Yandex.parseTrack(json("""{"id": 1, "title": "t", "available": false}"""))).available)
    }

    @Test
    fun trackKeepsR128() {
        val loud = json("""{"id": "5", "title": "Loud", "durationMs": 1000, "artists": [{"id": 1, "name": "A"}], "r128": {"i": -7.5, "tp": 0.4}}""")
        assertEquals(-7.5, Yandex.parseTrack(loud)?.loudness)
        assertNull(Yandex.parseTrack(json("""{"id": "6", "title": "Q", "artists": []}"""))?.loudness)
    }

    @Test
    fun parsesPlaylistAlbumArtist() {
        val playlist = assertNotNull(
            Yandex.parsePlaylist(
                json(
                    """
                    {"uid": 42, "kind": 3, "title": "Мне нравится", "trackCount": 217, "owner": {"uid": 42, "login": "folzy", "name": "Folzy"},
                     "cover": {"itemsUri": ["avatars.yandex.net/a/%%"]}}
                    """,
                ),
            ),
        )
        assertEquals("ympl:42:3", playlist.ref)
        assertEquals("Folzy", playlist.owner)
        assertEquals("https://avatars.yandex.net/a/400x400", playlist.coverUrl)
        assertEquals(217, playlist.trackCount)
        val album = assertNotNull(
            Yandex.parseAlbum(
                json("""{"id": 9, "title": "Come Over", "year": 2016, "releaseDate": "2016-08-12T00:00:00+03:00", "trackCount": 7, "artists": [{"id": 7, "name": "Lil Peep"}], "coverUri": "x/%%"}"""),
            ),
        )
        assertEquals("ymalb:9", album.ref)
        assertEquals("Lil Peep", album.artist)
        assertEquals(2016, album.year)
        assertEquals("2016-08-12", album.released)
        assertEquals(7, album.trackCount)
        assertEquals("https://music.yandex.ru/album/9", album.url)
        val artist = assertNotNull(Yandex.parseArtist(json("""{"id": 7, "name": "Lil Peep", "likesCount": 100}""")))
        assertEquals("yma:7", artist.ref)
        assertEquals(100, artist.followers)
        assertEquals("https://music.yandex.ru/artist/7", artist.url)
        assertNull(Yandex.parsePlaylist(json("""{"kind": 1, "title": "no uid"}""")))
        assertNull(Yandex.parseAlbum(json("""{"id": 1}""")))
        assertNull(Yandex.parseArtist(json("""{"name": "no id"}""")))
    }

    @Test
    fun tracksPageReadsReleaseDate() {
        val list = json(
            """
            [{"id": 1, "title": "One", "durationMs": 1000, "artists": [{"id": 7, "name": "X"}],
              "albums": [{"id": 9, "title": "Al", "releaseDate": "2023-04-05T00:00:00+03:00"}], "available": true},
             {"id": 2, "title": "Two", "durationMs": 1000, "artists": [{"id": 7, "name": "X"}],
              "albums": [{"id": 9, "title": "Al", "year": 2019}], "available": true}]
            """,
        )
        assertEquals(listOf("2023-04-05", "2019-01-01"), Yandex.artistTracksPage(list.items).map { it.released })
    }

    @Test
    fun parsesAccount() {
        val account = Yandex.parseAccount(json("""{"account": {"uid": 42, "displayName": "Folzy", "login": "f"}, "plus": {"hasPlus": true}}"""))
        assertEquals(ServiceAccount(name = "Folzy", avatarUrl = null, uid = "42", premium = true), account)
        assertNull(Yandex.parseAccount(json("""{"account": {"uid": "7", "login": "f"}}""")).premium)
        assertEquals("f", Yandex.parseAccount(json("""{"account": {"uid": "7", "login": "f"}}""")).name)
        val error = assertFailsWith<ServiceError> { Yandex.parseAccount(json("""{"account": {}}""")) }
        assertEquals("Яндекс Музыка: токен не подошёл", error.message)
    }

    // endregion

    // region Запросы

    @Test
    fun requestCarriesTokenAndHeaders() = runBlocking {
        result("""{"account": {"uid": 42, "displayName": "Folzy"}, "plus": {"hasPlus": false}}""")

        val account = yandex("y0_abc").account()

        val request = server.takeRequest()
        assertEquals("/account/status", request.url.encodedPath)
        assertEquals("OAuth y0_abc", request.headers["Authorization"])
        assertEquals("YandexMusicAndroid/24023621", request.headers["X-Yandex-Music-Client"])
        assertEquals("Yandex-Music-API", request.headers["User-Agent"])
        assertEquals("ru", request.headers["Accept-Language"])
        assertEquals(false, account.premium)
        assertEquals("42", account.uid)
    }

    @Test
    fun searchSendsQueryAndLimits() = runBlocking {
        result("""{"tracks": {"results": [{"id": 1, "title": "A", "artists": []}, {"id": 2, "title": "B", "artists": []}, {"title": "no id"}]}}""")

        val tracks = yandex().search("a+b я", limit = 1)

        val request = server.takeRequest()
        assertEquals("/search", request.url.encodedPath)
        assertEquals("a+b я", request.url.queryParameter("text"))
        assertEquals("track", request.url.queryParameter("type"))
        assertEquals("0", request.url.queryParameter("page"))
        assertEquals("false", request.url.queryParameter("nocorrect"))
        assertEquals(listOf("ym:1"), tracks.map { it.ref })
    }

    @Test
    fun searchMoreSplitsKinds() = runBlocking {
        result(
            """{"artists": {"results": [{"id": 7, "name": "X"}]}, "albums": {"results": [{"id": 9, "title": "Al"}]},
               "playlists": {"results": [{"uid": 1, "kind": 2, "title": "P"}]}}""",
        )

        val more = yandex().searchMore("x", 5)

        assertEquals("all", server.takeRequest().url.queryParameter("type"))
        assertEquals(listOf("yma:7"), more.artists.map { it.ref })
        assertEquals(listOf("ymalb:9"), more.albums.map { it.ref })
        assertEquals(listOf("ympl:1:2"), more.playlists.map { it.ref })
    }

    @Test
    fun artistPageHasHeaderTopAndAlbums() = runBlocking {
        result(
            """{"artist": {"id": 7, "name": "X", "likesCount": 5}, "stats": {"lastMonthListeners": 1234},
               "popularTracks": [{"id": 1, "title": "T", "artists": []}], "albums": [{"id": 9, "title": "Al"}]}""",
        )

        val page = yandex().artist("7")

        assertEquals("/artists/7/brief-info", server.takeRequest().url.encodedPath)
        assertEquals(1234, page.artist.listeners)
        assertEquals(listOf("ym:1"), page.top.map { it.ref })
        assertEquals(listOf("ymalb:9"), page.albums.map { it.ref })
    }

    @Test
    fun missingArtistAndAlbumAndPlaylistAreServiceErrors() {
        result("""{"artist": {}}""")
        assertEquals("Яндекс Музыка: артист не найден", assertFailsWith<ServiceError> { runBlocking { yandex().artist("1") } }.message)
        result("{}")
        assertEquals("Яндекс Музыка: альбом не найден", assertFailsWith<ServiceError> { runBlocking { yandex().album("1") } }.message)
        result("{}")
        assertEquals("Яндекс Музыка: плейлист не найден", assertFailsWith<ServiceError> { runBlocking { yandex().playlist("1", "2") } }.message)
    }

    @Test
    fun albumFlattensVolumes() = runBlocking {
        result("""{"id": 9, "title": "Al", "volumes": [[{"id": 1, "title": "A", "artists": []}], [{"id": 2, "title": "B", "artists": []}]]}""")

        val page = yandex().album("9")

        assertEquals("/albums/9/with-tracks", server.takeRequest().url.encodedPath)
        assertEquals(listOf("ym:1", "ym:2"), page.tracks.map { it.ref })
    }

    @Test
    fun playlistWithTracksInside() = runBlocking {
        result("""{"uid": 1, "kind": 2, "title": "P", "tracks": [{"id": 1, "track": {"id": 1, "title": "A", "artists": []}}]}""")

        val page = yandex().playlist("1", "2")

        val request = server.takeRequest()
        assertEquals("/users/1/playlists/2", request.url.encodedPath)
        assertEquals("true", request.url.queryParameter("rich-tracks"))
        assertEquals(listOf("ym:1"), page.tracks.map { it.ref })
    }

    @Test
    fun playlistWithoutTrackDataFetchesByIds() = runBlocking {
        result("""{"uid": 1, "kind": 2, "title": "P", "tracks": [{"id": 5, "albumId": 8}, {"id": 6}]}""")
        result("""[{"id": 5, "title": "A", "artists": []}, {"id": 6, "title": "B", "artists": []}]""")

        val page = yandex().playlist("1", "2")

        server.takeRequest()
        val byIds = server.takeRequest()
        assertEquals("POST", byIds.method)
        assertEquals("/tracks", byIds.url.encodedPath)
        assertEquals("track-ids=5%2C6", byIds.body!!.utf8())
        assertEquals(listOf("ym:5", "ym:6"), page.tracks.map { it.ref })
    }

    @Test
    fun likesFetchTracksWithAlbumIds() = runBlocking {
        result("""{"library": {"tracks": [{"id": "1", "albumId": "10"}, {"id": 2}, {"id": 3, "albumId": 30}]}}""")
        result("""[{"id": 1, "title": "A", "artists": []}]""")

        val tracks = yandex().likes("42", max = 2)

        assertEquals("/users/42/likes/tracks", server.takeRequest().url.encodedPath)
        assertEquals("track-ids=1%3A10%2C2", server.takeRequest().body!!.utf8())
        assertEquals(listOf("ym:1"), tracks.map { it.ref })
    }

    @Test
    fun tracksGoInChunksOfHundred() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().body("""{"result": []}""").build()
        }

        yandex().tracks((1..101).map { it.toString() })

        assertEquals(2, server.requestCount)
        assertEquals(100, server.takeRequest().body!!.utf8().split("%2C").size)
        assertEquals("track-ids=101", server.takeRequest().body!!.utf8())
    }

    @Test
    fun noIdsNoRequests() = runBlocking {
        assertTrue(yandex().tracks(emptyList()).isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun artistTracksPagesUntilTotal() = runBlocking {
        result("""{"tracks": [{"id": 1, "title": "A", "artists": [], "albums": [{"id": 9, "year": 2020}]}], "pager": {"total": 2}}""")
        result("""{"tracks": [{"id": 2, "title": "B", "artists": []}], "pager": {"total": 2}}""")

        val tracks = yandex().artistTracks("7", max = 10)

        assertEquals("0", server.takeRequest().url.queryParameter("page"))
        val second = server.takeRequest()
        assertEquals("1", second.url.queryParameter("page"))
        assertEquals("100", second.url.queryParameter("page-size"))
        assertEquals(listOf("ym:1", "ym:2"), tracks.map { it.track.ref })
        assertEquals("2020-01-01", tracks.first().released)
    }

    @Test
    fun newReleasesFetchAlbumsById() = runBlocking {
        result("""{"newReleases": [1, 2, 3]}""")
        result("""[{"id": 1, "title": "A"}, {"id": 2, "title": "B"}]""")

        val albums = yandex().newReleases(limit = 2)

        server.takeRequest()
        assertEquals("album-ids=1%2C2", server.takeRequest().body!!.utf8())
        assertEquals(listOf("ymalb:1", "ymalb:2"), albums.map { it.ref })
    }

    @Test
    fun errorStatusBecomesServiceError() {
        enqueue("{}", code = 403)

        val error = assertFailsWith<ServiceError> { runBlocking { yandex().account() } }

        assertEquals("Яндекс Музыка: токен не подошёл или устарел (HTTP 403)", error.message)
        enqueue("{}", code = 404)
        assertEquals("Яндекс Музыка: не найдено (HTTP 404)", assertFailsWith<ServiceError> { runBlocking { yandex().search("x", 1) } }.message)
    }

    @Test
    fun offlineGuardStopsRequests() {
        OfflineFlag.set(true)

        assertFailsWith<OfflineException> { runBlocking { yandex().account() } }

        assertEquals(0, server.requestCount)
    }

    // endregion

    // region Поток

    private fun downloadInfo(vararg variants: String) =
        "[" + variants.joinToString(",") { """{"codec": "mp3", $it, "downloadInfoUrl": "${server.url("/dl")}"}""" } + "]"

    @Test
    fun streamPicksMp3AndSignsLink() = runBlocking {
        result(downloadInfo(""""bitrateInKbps": 320""", """"bitrateInKbps": 192"""))
        enqueue(xml)

        val source = yandex().stream("123", maxKbps = 256)

        val infoRequest = server.takeRequest()
        assertEquals("/tracks/123/download-info", infoRequest.url.encodedPath)
        val xmlRequest = server.takeRequest()
        assertEquals("/dl", xmlRequest.url.encodedPath)
        assertEquals("OAuth y0_tok", xmlRequest.headers["Authorization"])
        assertEquals(StreamSource.File(link, "MP3 192"), source)
    }

    @Test
    fun streamLosslessAsksSignedFileInfo() = runBlocking {
        result("""{"downloadInfo": {"codec": "flac-mp4", "transport": "raw", "url": "https://cdn.example/a.mp4"}}""")

        val source = yandex().stream("5", maxKbps = Yandex.LOSSLESS_KBPS)

        val request = server.takeRequest()
        assertEquals("/get-file-info", request.url.encodedPath)
        assertEquals("1700000000", request.url.queryParameter("ts"))
        assertEquals("5", request.url.queryParameter("trackId"))
        assertEquals("lossless", request.url.queryParameter("quality"))
        assertEquals("flac-mp4,aac,he-aac,mp3", request.url.queryParameter("codecs"))
        assertEquals("raw", request.url.queryParameter("transports"))
        assertEquals(
            Yandex.fileInfoSign("1700000000", "5", "lossless", "flac-mp4,aac,he-aac,mp3", "raw"),
            request.url.queryParameter("sign"),
        )
        assertEquals(StreamSource.File("https://cdn.example/a.mp4", "FLAC"), source)
    }

    @Test
    fun losslessReadsUrlsListAndRejectsEncryptedAndOtherCodecs() = runBlocking {
        result("""{"downloadInfo": {"codec": "flac-mp4", "urls": ["https://cdn.example/b.mp4"]}}""")
        assertEquals("https://cdn.example/b.mp4", yandex().losslessUrl("1"))
        result("""{"downloadInfo": {"codec": "flac-mp4", "transport": "encraw", "url": "https://cdn.example/c"}}""")
        assertNull(yandex().losslessUrl("1"))
        result("""{"downloadInfo": {"codec": "mp3", "url": "https://cdn.example/d"}}""")
        assertNull(yandex().losslessUrl("1"))
        result("{}")
        assertNull(yandex().losslessUrl("1"))
    }

    @Test
    fun streamFallsBackToMp3WhenLosslessFails() = runBlocking {
        enqueue("{}", code = 403) // get-file-info: нет Плюса
        result(downloadInfo(""""bitrateInKbps": 320"""))
        enqueue(xml)

        val source = yandex().stream("123", maxKbps = Yandex.LOSSLESS_KBPS)

        assertEquals("/get-file-info", server.takeRequest().url.encodedPath)
        assertEquals("/tracks/123/download-info", server.takeRequest().url.encodedPath)
        assertEquals(StreamSource.File(link, "MP3 320"), source)
    }

    @Test
    fun streamBelowLosslessCapSkipsFileInfo() = runBlocking {
        result(downloadInfo(""""bitrateInKbps": 192"""))
        enqueue(xml)

        yandex().stream("123", maxKbps = 320)

        assertEquals("/tracks/123/download-info", server.takeRequest().url.encodedPath)
    }

    @Test
    fun streamWithoutMp3IsUnplayable() {
        result("""[{"codec": "aac", "bitrateInKbps": 256}]""")

        val error = assertFailsWith<Unplayable> { runBlocking { yandex().stream("1", 320) } }

        assertEquals(FallbackReason.Unavailable, error.reason)
        assertEquals("Яндекс Музыка: нет mp3 для этого трека", error.message)
    }

    @Test
    fun streamWithoutDownloadInfoUrlOrUnparsableXmlIsServiceError() {
        result("""[{"codec": "mp3", "bitrateInKbps": 192}]""")
        assertEquals("Яндекс Музыка: нет downloadInfoUrl", assertFailsWith<ServiceError> { runBlocking { yandex().stream("1", 320) } }.message)
        result(downloadInfo(""""bitrateInKbps": 192"""))
        enqueue("<download-info></download-info>")
        assertEquals("Яндекс Музыка: не разобрал ссылку на файл", assertFailsWith<ServiceError> { runBlocking { yandex().stream("1", 320) } }.message)
    }

    @Test
    fun previewOnlyTrackThrowsBeforeMediaResolution() {
        result(downloadInfo(""""bitrateInKbps": 128, "preview": true"""))

        val error = assertFailsWith<Unplayable> { runBlocking { yandex().stream("1", 320) } }

        assertEquals(FallbackReason.Preview, error.reason)
        assertEquals("Яндекс Музыка: доступно только превью", error.message)
        assertNull(error.preview)
        assertEquals(1, server.requestCount)
        assertEquals("/tracks/1/download-info", server.takeRequest().url.encodedPath)
    }

    @Test
    fun flaggedLosslessAndMp3PreviewCannotWinOverFullMp3() = runBlocking {
        result("""{"downloadInfo":{"codec":"flac-mp4","transport":"raw","preview":true,"url":"https://cdn.invalid/preview.mp4"}}""")
        result(downloadInfo(""""bitrateInKbps": 320, "preview": true""", """"bitrateInKbps": 192"""))
        enqueue(xml)
        val source = yandex().stream("1", Yandex.LOSSLESS_KBPS)
        assertEquals(StreamSource.File(link, "MP3 192"), source)
        assertEquals(3, server.requestCount)
        assertEquals("/get-file-info", server.takeRequest().url.encodedPath)
        assertEquals("/tracks/1/download-info", server.takeRequest().url.encodedPath)
        assertEquals("/dl", server.takeRequest().url.encodedPath)
    }

    // endregion

    @Test
    fun coverReplacesSizeMask() {
        assertEquals("https://avatars.yandex.net/x/400x400", Yandex.cover("avatars.yandex.net/x/%%"))
    }
}
