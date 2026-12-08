package com.folzy.sonar.core.model

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import org.junit.Test

class TrackTest {
    private val sample = """
        {"ref":"sc:123","title":"Song","artist":"Tyler, The Creator","artists":[
          {"ref":"sca:9","name":" Tyler, The Creator ","avatar_url":"https://a/x.jpg"},
          {"ref":"sca:9","name":"tyler, the creator"}],
         "album":{"ref":"scalb:5","title":"Album"},"duration_ms":215000,"cover_url":"https://c/y.jpg",
         "url":"https://soundcloud.com/s","explicit":true,"available":true,"plays":77,"tags":"hip-hop","extra":"ignored"}
    """.trimIndent()

    private fun track(vararg artists: ArtistRef, artist: String = "Solo") =
        Track(ref = "sc:1", title = "T", artist = artist, artists = artists.toList())

    @Test
    fun decodesServerJson() {
        val t = SonarJson.decodeFromString<Track>(sample)

        assertEquals("sc:123", t.ref)
        assertEquals("sc:123", t.id)
        assertEquals(215_000, t.durationMs)
        assertEquals("https://c/y.jpg", t.coverUrl)
        assertEquals("https://a/x.jpg", t.artists[0].avatarUrl)
        assertEquals("scalb:5", t.album?.ref)
        assertEquals(77, t.plays)
        assertNull(t.loudness)
        assertTrue(t.explicit)
        assertEquals(Service.Soundcloud, t.service)
    }

    @Test
    fun encodesWithSnakeCaseKeysAndNoNulls() {
        val t = SonarJson.decodeFromString<Track>(sample)

        val out = SonarJson.parseToJsonElement(SonarJson.encodeToString(t))

        assertEquals(215_000, out["duration_ms"].int)
        assertEquals("https://c/y.jpg", out["cover_url"].string)
        assertEquals(JsonNull, out["loudness"])
        assertFalse((out as kotlinx.serialization.json.JsonObject).containsKey("loudness"))
        assertEquals(t, SonarJson.decodeFromString<Track>(SonarJson.encodeToString(t)))
    }

    @Test
    fun missingOptionalFieldsGetDefaults() {
        val t = SonarJson.decodeFromString<Track>("""{"ref":"ym:1","title":"A","artist":"B"}""")

        assertEquals(emptyList(), t.artists)
        assertEquals(0, t.durationMs)
        assertFalse(t.explicit)
        assertTrue(t.available)
    }

    @Test
    fun artistKeysAreLowercasedTrimmedAndDeduplicated() {
        val t = SonarJson.decodeFromString<Track>(sample)

        assertEquals(listOf("tyler, the creator"), t.artistKeys)
        assertEquals("tyler, the creator", t.artistKey)
    }

    @Test
    fun artistKeysFallBackToArtistString() {
        assertEquals(listOf("solo"), track(artist = "  Solo ").artistKeys)
        assertEquals(listOf("a", "b"), track(ArtistRef("sca:1", "A"), ArtistRef("sca:2", " B "), ArtistRef("sca:3", "  ")).artistKeys)
    }

    @Test
    fun mainArtistRefSkipsMissingAndForeignRefs() {
        assertNull(track(ArtistRef("sca:0", "X")).mainArtistRef)
        assertNull(track(ArtistRef("vka:5", "X")).mainArtistRef)
        assertEquals("yma:7", track(ArtistRef("sca:0", "X"), ArtistRef("yma:7", "Y")).mainArtistRef)
        assertEquals("yta:abc", track(ArtistRef("yta:abc", "Y")).mainArtistRef)
    }

    @Test
    fun mainArtistNameFallsBackToArtist() {
        assertEquals("Solo", track().mainArtistName)
        assertEquals("Solo", track(ArtistRef("sca:1", "  ")).mainArtistName)
        assertEquals("Лид", track(ArtistRef("sca:1", " Лид ")).mainArtistName)
    }

    @Test
    fun serviceFromRefCoversAllKinds() {
        assertEquals(Service.Soundcloud, Service.fromRef("scpl:likes"))
        assertEquals(Service.Yandex, Service.fromRef("ympl:42:1003"))
        assertEquals(Service.Youtube, Service.fromRef("ytalb:x"))
        assertNull(Service.fromRef("vk:1"))
        assertNull(Service.fromRef("sp:1"))
        assertNull(Service.fromRef("pl_abc"))
        assertEquals(Service.Yandex, Service.Soundcloud.next)
        assertEquals(Service.Soundcloud, Service.Youtube.next)
    }

    @Test
    fun serviceSerializesAsRawName() {
        assertEquals("\"youtube\"", SonarJson.encodeToString(Service.Youtube))
        assertEquals(Service.Yandex, SonarJson.decodeFromString<Service>("\"yandex\""))
    }

    @Test
    fun registryParsesRefsByWholePrefix() {
        assertEquals(RefKind.Playlist, ServiceRegistry.parse("scpl:likes")?.kind)
        assertEquals(RefKind.Album, ServiceRegistry.parse("ymalb:1")?.kind)
        assertEquals(RefKind.Artist, ServiceRegistry.parse("spa:1")?.kind)
        assertEquals(ServiceID.Local, ServiceRegistry.serviceOf("local:/a.mp3"))
        assertNull(ServiceRegistry.parse("similar:sc:1"))
        assertNull(ServiceRegistry.parse(":1"))
        assertNull(ServiceRegistry.parse("sc"))
        assertNull(ServiceRegistry.parse("scx:1"))
    }

    @Test
    fun registryLookupsAndOrder() {
        assertEquals(ServiceID.Sc, ServiceRegistry.byKey("soundcloud")?.id)
        assertEquals(ServiceID.Sp, ServiceRegistry.byKey("sp")?.id)
        assertNull(ServiceRegistry.byKey("nope"))
        assertEquals(listOf("sc", "ym", "yt", "vk", "sp", "local"), ServiceRegistry.all.map { it.id.raw })
        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt, ServiceID.Sp), ServiceRegistry.implemented.map { it.id })
        assertTrue(ServiceRegistry.qualityRank("ym:1") < ServiceRegistry.qualityRank("sc:1"))
        assertEquals(ServiceRegistry.qualityOrder.size, ServiceRegistry.qualityRank("pl_x"))
    }

    @Test
    fun serviceErrorTexts() {
        assertEquals("Яндекс: токен не подошёл или устарел (HTTP 401)", ServiceError.http("Яндекс", 401).message)
        assertEquals("Яндекс: не найдено (HTTP 404)", ServiceError.http("Яндекс", 404).message)
        assertEquals("X: слишком много запросов, подожди минуту (HTTP 429)", ServiceError.http("X", 429).message)
        assertEquals("X: недоступно в твоей стране (HTTP 451)", ServiceError.http("X", 451).message)
        assertEquals("X: сервис ответил ошибкой (HTTP 500)", ServiceError.http("X", 500).message)
        assertEquals(ServiceError.http("X", 500), ServiceError.http("X", 500))
    }

    @Test
    fun outcomeRewardScale() {
        assertEquals(-2.0, Outcome.reward(0, 200_000, manualSkip = true, disliked = true))
        assertEquals(1.5, Outcome.reward(10_000, 200_000, manualSkip = true, liked = true))
        assertEquals(-1.0, Outcome.reward(10_000, 200_000, manualSkip = true))
        assertEquals(-1.0, Outcome.reward(40_000, 400_000, manualSkip = true))
        assertEquals(-0.4, Outcome.reward(80_000, 200_000, manualSkip = true))
        assertEquals(0.0, Outcome.reward(120_000, 200_000, manualSkip = true))
        assertEquals(1.0, Outcome.reward(160_000, 200_000, manualSkip = true))
        assertEquals(0.0, Outcome.reward(10_000, 200_000, manualSkip = false))
        assertEquals(1.0, Outcome.reward(150_000, 0, manualSkip = false))
        assertEquals(-1.0, Outcome.reward(10_000, 0, manualSkip = true))
        assertEquals(0.0, Outcome.reward(60_000, 0, manualSkip = true))
    }

    @Test
    fun jsonPathHelpersAreNullSafe() {
        val json = SonarJson.parseToJsonElement("""{"a":{"b":[{"id":7},{"id":"s"}],"f":1.0,"g":1.5,"t":true,"n":"5"}}""")

        assertEquals(7, json.at("a", "b", 0, "id").int)
        assertEquals("7", json.at("a", "b", 0, "id").idString)
        assertEquals("s", json.at("a", "b", 1, "id").idString)
        assertEquals(1, json.at("a", "f").int)
        assertNull(json.at("a", "g").int)
        assertEquals(1.5, json.at("a", "g").number)
        assertEquals(true, json.at("a", "t").bool)
        assertNull(json.at("a", "n").int)
        assertNull(json.at("a", "t").string)
        assertTrue(json.at("x", "y", 3).isNull)
        assertEquals(2, json.at("a", "b").items.size)
        assertEquals(emptyList(), json.at("a", "f").items)
        assertTrue(json.at("a").isObject)
    }
}
