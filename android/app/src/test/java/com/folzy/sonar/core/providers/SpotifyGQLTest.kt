package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.isObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/**
 * Разбор ответов внутреннего GraphQL веб-плеера Spotify — те же случаи, что `SpotifyGQLTests.swift` и Rust-тесты
 * `providers/spotify_gql.rs`, на тех же образцах (`resources/sp/sp_*.json`; имя и логин аккаунта обезличены).
 */
class SpotifyGQLTest {
    private fun fixture(name: String): JsonElement {
        val text = checkNotNull(javaClass.getResourceAsStream("/sp/sp_$name.json")) { "нет фикстуры $name" }
            .use { it.readBytes().decodeToString() }
        return SonarJson.parseToJsonElement(text)["data"]
    }

    private fun json(text: String) = SonarJson.parseToJsonElement(text)

    @Test
    fun idsFromUris() {
        assertEquals("5Z01UMMf7V1o0MzF86s6WJ", SpotifyGQL.id("spotify:track:5Z01UMMf7V1o0MzF86s6WJ", "track"))
        assertNull(SpotifyGQL.id("spotify:album:5Z01UMMf7V1o0MzF86s6WJ", "track"))
        assertNull(SpotifyGQL.id("spotify:track:", "track"))
        assertNull(SpotifyGQL.id("spotify:trackx:1", "track"))
        assertNull(SpotifyGQL.id(null, "track"))
    }

    @Test
    fun idsThatAreNotBase62Of22AreRejected() {
        assertNull(SpotifyGQL.id("spotify:track:short", "track"), "короткий")
        assertNull(SpotifyGQL.id("spotify:track:5Z01UMMf7V1o0MzF86s6WJJ", "track"), "длинный")
        assertNull(SpotifyGQL.id("spotify:track:5Z01UMMf7V1o0MzF86s6W/", "track"), "слэш в id")
        assertNull(SpotifyGQL.id("spotify:track:5Z01UMMf7V1o0MzF86s6W?", "track"), "вопрос в id")
        assertTrue(SpotifyGQL.isId("5Z01UMMf7V1o0MzF86s6WJ"))
        assertFalse(SpotifyGQL.isId("5Z01UMMf7V1o0MzF86s6W\n"))
    }

    @Test
    fun biggestImageEvenWithoutSizes() {
        assertEquals("c", SpotifyGQL.bestSource(json("""[{"url":"a","width":300},{"url":"b","width":64},{"url":"c","width":640}]""")))
        assertEquals("640", SpotifyGQL.bestSource(json("""[{"url":"300"},{"url":"64"},{"url":"640"}]""")))
        assertNull(SpotifyGQL.bestSource(JsonArray(emptyList())))
    }

    @Test
    fun searchTracksLiveShape() {
        val tracks = SpotifyGQL.searchTracks(fixture("search_tracks"))
        assertEquals(2, tracks.size)
        val t = tracks[0]
        assertTrue(t.ref.startsWith("sp:") && t.ref.length > 10)
        assertTrue(t.title.isNotEmpty() && t.artist.isNotEmpty())
        assertTrue(t.durationMs > 60_000)
        assertEquals(true, t.album?.ref?.startsWith("spalb:"))
        assertEquals(true, t.coverUrl?.contains("b273"), "640-я обложка")
        assertEquals(true, t.url?.startsWith("https://open.spotify.com/track/"))
        assertEquals(ServiceID.Sp, ServiceRegistry.serviceOf(t.ref))
    }

    @Test
    fun searchDesktopAllSections() {
        val data = fixture("search_desktop")
        assertTrue(SpotifyGQL.searchTracks(data).isNotEmpty())
        val more = SpotifyGQL.searchMore(data)
        assertEquals("Eminem", more.artists.firstOrNull()?.name)
        assertNotNull(more.artists.first().avatarUrl)
        val album = more.albums.first()
        assertTrue(album.ref.startsWith("spalb:") && album.year != null && album.artist.isNotEmpty())
        val list = more.playlists.first()
        assertTrue(list.ref.startsWith("sppl:") && list.owner.isNotEmpty() && list.coverUrl != null)
    }

    @Test
    fun artistOverviewAndTopTracks() {
        val overview = assertNotNull(SpotifyGQL.artistOverview(fixture("artist_overview")))
        assertEquals("spa:7dGJo4pcD2V6oG8kP0tJRR", overview.artist.ref)
        assertTrue((overview.artist.followers ?: 0) > 1_000_000)
        assertEquals(2, overview.top.size)
        assertEquals(true, overview.top[0].coverUrl?.contains("b273"), "без размеров — последняя, 640")
        assertTrue(overview.top[0].explicit)
    }

    @Test
    fun discographyReleasesTakeArtist() {
        val by = ArtistRef(ref = "spa:7dGJo4pcD2V6oG8kP0tJRR", name = "Eminem")
        val page = SpotifyGQL.discography(fixture("discography_all"), by)
        assertTrue(page.rows.isNotEmpty())
        assertTrue(page.seen > 0)
        assertNotNull(page.total)
        assertTrue(page.rows.all { it.artist == "Eminem" && it.ref.startsWith("spalb:") && it.year != null })
        assertEquals("2026-11-13", page.rows[0].released)
        assertEquals(listOf("single", "single", "ep"), page.rows.map { it.kind })
    }

    @Test
    fun releaseKindMapsKnownAndIgnoresUnknown() {
        fun kind(type: String?): String? {
            val typeField = if (type == null) "" else ",\"type\":\"$type\""
            return SpotifyGQL.album(json("""{"uri":"spotify:album:5Z01UMMf7V1o0MzF86s6WJ","name":"X"$typeField}"""))!!.kind
        }
        assertEquals("album", kind("ALBUM"))
        assertEquals("single", kind("SINGLE"))
        assertEquals("ep", kind("EP"))
        assertEquals("compilation", kind("COMPILATION"))
        assertNull(kind("MIXTAPE"))
        assertNull(kind(null))
    }

    @Test
    fun albumTracksTakeOuterAlbum() {
        val found = assertNotNull(SpotifyGQL.albumPage(fixture("album")))
        assertEquals("The Marshall Mathers LP", found.album.title)
        assertEquals("2000-05-23", found.album.released)
        assertEquals(18, found.album.trackCount)
        assertEquals("album", found.album.kind)
        assertEquals(3, found.page.seen)
        assertEquals(18, found.page.total)
        assertEquals("The Marshall Mathers LP", found.page.rows[0].album?.title)
        assertEquals(found.album.coverUrl, found.page.rows[0].coverUrl)
    }

    /** `trackUnion` образца с подменой полей: [edit] получает изменяемую копию объекта трека. */
    private fun trackData(edit: (MutableMap<String, JsonElement>) -> Unit = {}): JsonElement {
        val union = fixture("track")["trackUnion"].jsonObject.toMutableMap().also(edit)
        return JsonObject(mapOf("trackUnion" to JsonObject(union)))
    }

    private fun artistItems(vararg pairs: Pair<String, String>): JsonObject = JsonObject(
        mapOf(
            "items" to JsonArray(
                pairs.map { (id, name) ->
                    JsonObject(
                        mapOf(
                            "uri" to JsonPrimitive("spotify:artist:$id"),
                            "profile" to JsonObject(mapOf("name" to JsonPrimitive(name))),
                        ),
                    )
                },
            ),
        ),
    )

    @Test
    fun singleTrackLiveShape() {
        val t = assertNotNull(SpotifyGQL.trackUnion(fixture("track")))
        assertEquals("sp:6gBFPUFcJLzWGx4lenP6h2", t.ref)
        assertEquals("goosebumps", t.title)
        assertEquals("Travis Scott", t.artist)
        assertEquals("spa:0Y5tJX1MQlPlqiwlOH1tJY", t.artists[0].ref)
        assertEquals("spalb:42WVQWuf1teDysXiOupIZt", t.album?.ref)
        assertEquals("Birds In The Trap Sing McKnight", t.album?.title)
        assertEquals(true, t.coverUrl?.contains("b273"), "640-я обложка")
        assertEquals(243_836, t.durationMs)
        assertTrue(t.explicit)
        assertEquals("https://open.spotify.com/track/6gBFPUFcJLzWGx4lenP6h2", t.url)
        assertEquals(ServiceID.Sp, ServiceRegistry.serviceOf(t.ref))
    }

    @Test
    fun singleTrackJoinsFirstAndOtherArtists() {
        val data = trackData {
            it["otherArtists"] = artistItems("2YZyLoL8N0Wb9xBt1NhZWg" to "Kendrick Lamar", "1111111111111111111111" to "Third")
        }
        val t = assertNotNull(SpotifyGQL.trackUnion(data))
        assertEquals("Travis Scott, Kendrick Lamar, Third", t.artist)
        assertEquals(3, t.artists.size)
        // уже готовый `artists.items` (как в поиске) главнее
        val ready = trackData {
            it["otherArtists"] = artistItems("2YZyLoL8N0Wb9xBt1NhZWg" to "Kendrick Lamar")
            it["artists"] = artistItems("9999999999999999999999" to "Only")
        }
        assertEquals("Only", SpotifyGQL.trackUnion(ready)?.artist)
    }

    @Test
    fun singleTrackOnlyFirstArtist() {
        val data = trackData { it.remove("otherArtists") }
        assertEquals("Travis Scott", SpotifyGQL.trackUnion(data)?.artist)
    }

    @Test
    fun singleTrackThatIsNotATrackIsNull() {
        assertNull(SpotifyGQL.trackUnion(trackData { it["__typename"] = JsonPrimitive("NotFound") }))
        assertNull(SpotifyGQL.trackUnion(json("""{"trackUnion": null}""")))
        assertNull(SpotifyGQL.trackUnion(json("{}")))
    }

    @Test
    fun trackOpIsRegistered() {
        assertEquals("getTrack", SpotifyGQL.Op.Track.operationName)
        assertEquals(64, SpotifyGQL.Op.Track.builtin.length)
        assertNull(SpotifyGQL.Op.Track.chunk)
        val hashes = SpotifyHashes()
        assertEquals(SpotifyGQL.Op.Track.builtin, hashes.hash(SpotifyGQL.Op.Track))
        assertTrue(hashes.adopt(mapOf("getTrack" to "a".repeat(64))))
        assertEquals("a".repeat(64), hashes.hash(SpotifyGQL.Op.Track))
    }

    @Test
    fun playlistHeadAndRows() {
        val result = SpotifyGQL.playlistPage(fixture("playlist"))
        assertEquals("sppl:3xqcAMgjHGrv3ElA51zZRj", result.head?.ref)
        assertEquals(53, result.head?.trackCount)
        assertEquals(2, result.page.rows.size)
        assertEquals(53, result.page.total)
        assertTrue(result.page.rows[0].artists.size >= 2)
    }

    @Test
    fun librarySkipsMissingAndNonPlaylists() {
        val likes = SpotifyGQL.libraryTracks(fixture("library_tracks"))
        assertEquals(listOf(1, 2), listOf(likes.rows.size, likes.seen), "«не найдено» — мимо, но в счёт страницы")
        assertEquals(2, likes.total)
        val lists = SpotifyGQL.libraryPlaylists(fixture("library_v3"))
        assertEquals(listOf(1, 3), listOf(lists.rows.size, lists.seen))
    }

    @Test
    fun accountFromProfileAndProduct() {
        val account = SpotifyGQL.account(fixture("profile"), fixture("account"))
        assertEquals("Tester", account.name)
        assertEquals("testuser", account.uid)
        assertEquals("https://i.scdn.co/image/avatar300", account.avatarUrl)
        assertEquals(true, account.premium)
        assertNull(SpotifyGQL.account(fixture("profile"), null).premium)
    }

    @Test
    fun scanFindsOpsAndChunks() {
        val js = """x=new aX.l("fetchLibraryTracks","query","087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",null),y=new aX.l("addToLibrary","mutation","1111111111111111111111111111111111111111111111111111111111111111",null);u.u=e=>""+(({1872:"xpui-routes-playlist",4241:"xpui-routes-search"})[e]||e)+"."+({1872:"aaaa1111",4241:"b12d67ce",99:"33ddb874"})[e]+".js",u.miniCssF"""
        val found = SpotifyGQL.scan(js)
        assertEquals(SpotifyGQL.Op.LibraryTracks.builtin, found["fetchLibraryTracks"])
        assertEquals(2, found.size)
        val main = "https://open.spotifycdn.com/cdn/build/web-player/web-player.e2037ec6.js"
        assertEquals(
            "https://open.spotifycdn.com/cdn/build/web-player/xpui-routes-search.b12d67ce.js",
            SpotifyGQL.chunkUrl(main, js, "xpui-routes-search"),
        )
        assertNull(SpotifyGQL.chunkUrl(main, js, "xpui-routes-nope"))
        val html = """<script src="https://open.spotifycdn.com/cdn/build/web-player/vendor~web-player.eadaf34e.js"></script><script src="https://open.spotifycdn.com/cdn/build/web-player/web-player.e2037ec6.js"></script><link href="https://open.spotifycdn.com/cdn/build/web-player/web-player.e2037ec6.js">"""
        assertEquals(2, SpotifyGQL.scriptUrls(html).size)
    }

    @Test
    fun hashesAdoptOnlyKnownChanges() {
        val hashes = SpotifyHashes()
        assertEquals(SpotifyGQL.Op.Album.builtin, hashes.hash(SpotifyGQL.Op.Album))
        assertFalse(hashes.adopt(mapOf("getAlbum" to SpotifyGQL.Op.Album.builtin)))
        assertTrue(hashes.adopt(mapOf("getAlbum" to "f".repeat(64), "unknownOp" to "e".repeat(64))))
        assertEquals("f".repeat(64), hashes.hash(SpotifyGQL.Op.Album))
    }

    @Test
    fun requestBodyShape() {
        val body: JsonElement = SpotifyGQL.body(SpotifyGQL.Op.SearchTracks, "abc", JsonObject(mapOf("searchTerm" to JsonPrimitive("x"))))
        assertEquals("searchTracks", body["operationName"].jsonPrimitive.content)
        assertEquals("abc", body["extensions"]["persistedQuery"]["sha256Hash"].jsonPrimitive.content)
        assertEquals(1, body["extensions"]["persistedQuery"]["version"].jsonPrimitive.int)
        assertEquals("x", body["variables"]["searchTerm"].jsonPrimitive.content)
    }

    @Test
    fun dataOrClearError() {
        assertTrue(SpotifyGQL.data(json("""{"data": {"me": null}}""")).isObject)
        val unauthorized = json("""{"data": null, "errors": [{"message": "Exception while fetching data (/me) : User is not authorized"}]}""")
        assertEquals(Spotify.SP_DC_BAD, assertFailsWith<ServiceError> { SpotifyGQL.data(unauthorized) }.message)
        assertFailsWith<ServiceError> { SpotifyGQL.data(JsonPrimitive("Invalid query hash")) }
    }
}
