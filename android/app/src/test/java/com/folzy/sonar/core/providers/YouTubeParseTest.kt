package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonElement
import org.junit.Test

/**
 * Разбор ответов YouTube Music без сети — те же случаи и те же сохранённые ответы (`resources/yt/yt_*.json`), что в
 * `ios/SonarTests/YouTubeTests.swift` и Rust-тестах `providers/youtube/parse.rs`. Адреса потоков в фикстурах тестовые.
 */
class YouTubeParseTest {
    private fun fixture(name: String): JsonElement {
        val stream = checkNotNull(javaClass.getResourceAsStream("/yt/yt_$name.json")) { "нет фикстуры $name" }
        return SonarJson.parseToJsonElement(stream.use { it.readBytes().decodeToString() })
    }

    private fun json(text: String): JsonElement = SonarJson.parseToJsonElement(text)

    @Test
    fun searchSongsParseTrackFields() {
        val tracks = YTParse.searchTracks(fixture("search_songs"))
        assertEquals(4, tracks.size)
        val first = tracks[0]
        assertEquals("yt:q7mwXbOw58g", first.ref)
        assertEquals("Star Shopping", first.title)
        assertEquals("Cut-Off", first.artist)
        assertEquals("yta:UCIzdQrjdn8XVyWI4p7N55SA", first.artists.first().ref)
        assertEquals("ytalb:MPREb_2EPG9Eh31Fr", first.album?.ref)
        assertEquals(146_000, first.durationMs)
        assertEquals(1200, first.plays)
        assertEquals("https://music.youtube.com/watch?v=q7mwXbOw58g", first.url)
        assertTrue(first.coverUrl?.contains("=w544-h544") == true)
        assertEquals(Service.Youtube, first.service)
        val peep = tracks[1]
        assertEquals("Lil Peep", peep.artist)
        assertEquals(245_000, peep.durationMs)
        assertEquals(251_000_000, peep.plays)
        assertEquals("Come Over When You're Sober, Pt. 2", peep.album?.title)
    }

    @Test
    fun searchArtistsAlbumsPlaylists() {
        val artists = YTParse.searchArtists(fixture("search_artists"))
        assertEquals(3, artists.size)
        assertEquals("yta:UCxcyWcW0kZFGRyetDHr3UuA", artists[0].ref)
        assertEquals("LiL PEEP", artists[0].name)
        val albums = YTParse.searchAlbums(fixture("search_albums"))
        assertEquals("ytalb:MPREb_onqktzsmdxw", albums[0].ref)
        assertEquals("Lil Peep", albums[0].artist)
        assertEquals(2015, albums[0].year)
        assertEquals("Lil Peep и ILOVEMAKONNEN", albums[1].artist)
        assertTrue(albums[0].coverUrl?.contains("544") == true)
        val lists = YTParse.searchPlaylists(fixture("search_playlists"))
        assertEquals("ytpl:PLFQ6IvlXwKtgvr-BripRdnRS2cediaKA6", lists[0].ref)
        assertEquals("metlast", lists[0].owner)
        assertTrue(lists[0].coverUrl?.startsWith("https://i.ytimg.com/") == true)
    }

    @Test
    fun artistPageHeaderTopAlbums() {
        val page = YTParse.artistPage(fixture("artist"), "UCxcyWcW0kZFGRyetDHr3UuA")
        assertEquals("LiL PEEP", page.artist.name)
        assertEquals("yta:UCxcyWcW0kZFGRyetDHr3UuA", page.artist.ref)
        assertTrue(page.artist.avatarUrl?.contains("=w544-h544") == true)
        assertEquals(3, page.top.size)
        assertEquals("yt:DmhdcDQt7Dk", page.top[0].ref)
        assertEquals("Lil Peep и XXXTENTACION", page.top[0].artist)
        assertEquals("ytalb:MPREb_K4OwytHjekv", page.top[0].album?.ref)
        assertEquals("OLAK5uy_m2QvXUMCoZqqmp1JMnlY_dncmcaLj2ehM", page.allTracks)
        val diamonds = assertNotNull(page.albums.firstOrNull { it.ref == "ytalb:MPREb_nEhq7bxafxu" })
        assertEquals("DIAMONDS", diamonds.title)
        assertEquals(2023, diamonds.year)
        assertEquals("LiL PEEP", diamonds.artist)
        assertFailsWith<ServiceError> { YTParse.artistPage(json("{}"), "UC1") }
    }

    @Test
    fun albumPageFillsTracksFromHeader() {
        val page = YTParse.albumPage(fixture("album"), "MPREb_onqktzsmdxw")
        assertEquals("The Way I See Things", page.album.title)
        assertEquals("Lil Peep", page.album.artist)
        assertEquals(2015, page.album.year)
        assertEquals(1, page.album.trackCount)
        assertEquals("yta:UCxcyWcW0kZFGRyetDHr3UuA", page.album.artists.first().ref)
        val track = page.tracks.first()
        assertEquals("yt:C4gVlt46voo", track.ref)
        assertEquals(131_000, track.durationMs)
        assertEquals("Lil Peep", track.artist)
        assertEquals("ytalb:MPREb_onqktzsmdxw", track.album?.ref)
        assertEquals(page.album.coverUrl, track.coverUrl)
    }

    @Test
    fun playlistPageAndContinuation() {
        val page = YTParse.playlistPage(fixture("playlist"), "PLwNv9Hhd8gZjNoQdpd2kBa3fwXNeJjzDX")
        assertEquals("500 Greatest Love Songs Of All Time", page.playlist.title)
        assertEquals("Inko Infinity2", page.playlist.owner)
        assertEquals(500, page.playlist.trackCount)
        assertTrue(page.playlist.coverUrl?.endsWith("=s544") == true)
        assertEquals(3, page.tracks.size)
        assertEquals("I Will Always Love You", page.tracks[0].title)
        assertEquals("Whitney Houston", page.tracks[0].artist)
        assertEquals(274_000, page.tracks[0].durationMs)
        assertNotNull(page.next)
        val more = YTParse.continuationPage(fixture("playlist_cont"))
        assertEquals(3, more.tracks.size)
        assertEquals("yt:qxZInIyOBXk", more.tracks[0].ref)
        assertNotNull(more.next)
        assertFailsWith<ServiceError> { YTParse.playlistPage(json("{}"), "PL1") }
    }

    @Test
    fun nextSkipsSeed() {
        val tracks = YTParse.nextTracks(fixture("next"), "q7mwXbOw58g")
        assertTrue(tracks.isNotEmpty())
        assertTrue(tracks.none { it.ref == "yt:q7mwXbOw58g" })
        assertEquals("yt:8aaoYbPXOPs", tracks[0].ref)
        assertEquals("Fuck Love", tracks[0].title)
        assertEquals(147_000, tracks[0].durationMs)
        assertEquals("XXXTENTACION и Trippie Redd", tracks[0].artist)
        assertEquals("ytalb:MPREb_Tr9YVfRfip1", tracks[0].album?.ref)
    }

    @Test
    fun playerPicksAacOnly() {
        val formats = YTParse.playerFormats(fixture("player_ios"))
        assertEquals(listOf(139, 140, 249, 250, 251), formats.map { it.itag })
        assertTrue(formats.all { it.mime.startsWith("audio/") })
        // ExoPlayer с AAC-выбором как на iPhone: и «Высокое», и «Обычное» без 141 — AAC 128
        assertEquals(140, YTParse.pickFormat(formats, true)?.itag)
        assertEquals(140, YTParse.pickFormat(formats, false)?.itag)
        assertEquals("AAC 128", YTParse.qualityLabel(assertNotNull(YTParse.pickFormat(formats, true))))
        val premium = formats + YtFormat(141, "u", "audio/mp4; codecs=\"mp4a.40.2\"", 256_000)
        assertEquals(141, YTParse.pickFormat(premium, true)?.itag)
        assertEquals(140, YTParse.pickFormat(premium, false)?.itag)
        assertEquals("AAC 256", YTParse.qualityLabel(premium.last()))
        val opusOnly = listOf(YtFormat(251, "u", "audio/webm; codecs=\"opus\"", 160_000))
        assertNull(YTParse.pickFormat(opusOnly, true))
        val otherAac = listOf(YtFormat(139, "u", "audio/mp4", 48_000))
        assertEquals("AAC 48", YTParse.pickFormat(otherAac, false)?.let(YTParse::qualityLabel))
    }

    @Test
    fun playerErrorHasReason() {
        val blocked = json("""{"playabilityStatus": {"status": "LOGIN_REQUIRED", "reason": "Sign in to confirm you're not a bot"}}""")
        val error = assertFailsWith<ServiceError> { YTParse.playerFormats(blocked) }
        assertEquals("YouTube Music: трек не играется (Sign in to confirm you're not a bot)", error.message)
        val empty = json("""{"playabilityStatus": {"status": "OK"}, "streamingData": {"adaptiveFormats": []}}""")
        assertFailsWith<ServiceError> { YTParse.playerFormats(empty) }
    }

    @Test
    fun accountAndPremium() {
        val value = json(
            """
            {"responseContext": {"serviceTrackingParams": [{"service": "GFEEDBACK", "params": [{"key": "has_unlimited_entitlement", "value": "True"}]}]},
             "actions": [{"openPopupAction": {"popup": {"multiPageMenuRenderer": {"header": {"activeAccountHeaderRenderer": {
               "accountName": {"runs": [{"text": "Folzy"}]},
               "accountPhoto": {"thumbnails": [{"url": "https://yt3.ggpht.com/a=s48", "width": 48}, {"url": "https://yt3.ggpht.com/a=s88", "width": 88}]}
             }}}}}}]}
            """,
        )
        val account = YTParse.account(value)
        assertEquals("Folzy", account.name)
        assertEquals(true, account.premium)
        assertEquals("https://yt3.ggpht.com/a=s544", account.avatarUrl)
        assertFailsWith<ServiceError> { YTParse.account(json("{}")) }
        assertNull(YTParse.premium(json("{}")))
    }

    @Test
    fun librarySkipsLikesAndDupes() {
        fun item(id: String, title: String) =
            """{"musicTwoRowItemRenderer": {"title": {"runs": [{"text": "$title"}]}, "subtitle": {"runs": [{"text": "Плейлист"}, {"text": " • "}, {"text": "Folzy", "navigationEndpoint": {"browseEndpoint": {"browseId": "UC1", "browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_USER_CHANNEL"}}}}}, {"text": " • "}, {"text": "12 треков"}]}, "navigationEndpoint": {"browseEndpoint": {"browseId": "$id"}}}}"""
        val items = listOf(item("VLLM", "Понравившиеся"), item("VLPL1", "Мой"), item("VLPL1", "Мой"), item("FEmusic_x", "не плейлист"))
        val got = YTParse.libraryPlaylists(json("""{"items": [${items.joinToString(",")}]}"""))
        assertEquals(1, got.size)
        assertEquals("ytpl:PL1", got.first().ref)
        assertEquals("Folzy", got.first().owner)
        assertEquals(12, got.first().trackCount)
    }

    @Test
    fun helpers() {
        assertEquals(3_723_000, YTParse.parseDuration("1:02:03"))
        assertNull(YTParse.parseDuration("abc"))
        assertEquals(61_500_000, YTParse.parseCount("61,5 млн слушателей"))
        assertEquals(422_000, YTParse.parseCount("422 тыс. просмотров"))
        assertEquals(1234, YTParse.parseCount("1,234 plays"))
        assertEquals(1200, YTParse.parseCount("1.2K plays"))
        assertNull(YTParse.parseCount("нет"))
        assertEquals(2015, YTParse.lastYear("Сингл • 2015"))
        assertNull(YTParse.lastYear("12 треков"))
        assertEquals("https://lh3.googleusercontent.com/x=w544-h544-l90-rj", YTParse.upscale("https://lh3.googleusercontent.com/x=w60-h60-l90-rj"))
        assertEquals("https://i.ytimg.com/vi/x/hq.jpg?a=w60-h60", YTParse.upscale("https://i.ytimg.com/vi/x/hq.jpg?a=w60-h60"))
        assertEquals("PL1", YTParse.stripVL("VLPL1"))
        assertEquals("OLAK5", YTParse.stripVL("OLAK5"))
    }

    // Проверка id и ссылок: адрес из непроверенного id не собираем

    @Test
    fun videoIdIsElevenSafeCharacters() {
        assertTrue(YTParse.isVideoId("dQw4w9WgXcQ"))
        assertTrue(YTParse.isVideoId("a-_Z09abcde"))
        assertFalse(YTParse.isVideoId(""))
        assertFalse(YTParse.isVideoId("short"))
        assertFalse(YTParse.isVideoId("dQw4w9WgXcQ1"))
        assertFalse(YTParse.isVideoId("dQw4w9WgXc/"))
        assertFalse(YTParse.isVideoId("dQw4w9WgX c"))
        assertFalse(YTParse.isVideoId("dQw4w9WgXc\n"))
        assertFalse(YTParse.isVideoId("../../a?b=c"))
    }

    @Test
    fun browseIdRejectsPathAndQueryCharacters() {
        assertTrue(YTParse.isBrowseId("UCxcyWcW0kZFGRyetDHr3UuA"))
        assertTrue(YTParse.isBrowseId("MPREb_onqktzsmdxw"))
        assertTrue(YTParse.isBrowseId("OLAK5uy_m2QvXUMCoZqqmp1JMnlY_dncmcaLj2ehM"))
        assertFalse(YTParse.isBrowseId(""))
        assertFalse(YTParse.isBrowseId("UC/../x"))
        assertFalse(YTParse.isBrowseId("UC?x=1"))
        assertFalse(YTParse.isBrowseId("UC x"))
        assertFalse(YTParse.isBrowseId("UC#x"))
    }

    @Test
    fun urlsAreBuiltOnlyFromValidIds() {
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", YTParse.trackUrl("dQw4w9WgXcQ"))
        assertEquals("https://music.youtube.com/channel/UCxcyWcW0kZFGRyetDHr3UuA", YTParse.artistUrl("UCxcyWcW0kZFGRyetDHr3UuA"))
        assertEquals("https://music.youtube.com/browse/MPREb_onqktzsmdxw", YTParse.albumUrl("MPREb_onqktzsmdxw"))
        assertNull(YTParse.trackUrl("x&list=evil"))
        assertNull(YTParse.artistUrl("UC/evil"))
        assertNull(YTParse.albumUrl("MP REb"))
    }

    @Test
    fun trackWithBrokenVideoIdIsDropped() {
        val item = json(
            """{"playlistItemData": {"videoId": "bad/id"},
              "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "T"}]}}}]}""",
        )
        assertNull(YTParse.track(item))
    }
}
