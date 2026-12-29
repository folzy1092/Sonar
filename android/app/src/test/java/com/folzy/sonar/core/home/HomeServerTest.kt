package com.folzy.sonar.core.home

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** «Продолжить с другого устройства» и чарты — те же случаи, что в `ios/SonarTests/HomeServerTests.swift`, `home-server.test.ts`. */
class HomeServerTest {
    private fun bytes(json: String) = json.toByteArray()

    private fun elsewhere(ref: String = "sc:1", at: Long = 1000): Elsewhere = requireNotNull(
        Elsewhere.parse(
            bytes("""{"state":{"ref":"$ref","position_ms":5000,"track":{"title":"zombie","artist":"A"}},"updated_at":$at,"device":{"name":"PC","platform":"windows"}}"""),
        ),
    )

    // --- Elsewhere

    @Test
    fun `offers fresh other track with a title`() {
        assertTrue(HomeServerMath.shouldOffer(elsewhere(), currentRef = null, now = 2000))
        assertFalse(HomeServerMath.shouldOffer(elsewhere(), currentRef = "sc:1", now = 2000))
        assertFalse(HomeServerMath.shouldOffer(elsewhere(at = 0), currentRef = null, now = HomeServerMath.FRESH_MS + 1))
        assertFalse(HomeServerMath.shouldOffer(null, currentRef = null, now = 0))
        val untitled = Elsewhere.parse(bytes("""{"state":{"ref":"sc:9","track":{"title":""}},"updated_at":1000,"device":{}}"""))
        assertFalse(HomeServerMath.shouldOffer(untitled, currentRef = null, now = 2000))
    }

    @Test
    fun `parses the player state from docs api`() {
        val body = """
            {"state":{"device_id":"d_1","ref":"sc:2296053116","context":"favorites","is_playing":true,"position_ms":41000,
              "queue":["sc:1","ym:2"],"queue_index":0,"queue_total":9,"shuffle":false,"repeat":"off","client_ts":1794340534779,
              "track":{"title":"zombie","artist":"cowboyclicker","cover_url":"https://c","duration_ms":180000,
                       "album":{"ref":"ymalb:9","title":"Come Over"}}},
             "updated_at":1794340534779,"device":{"id":"d_1","name":"Мой ПК","platform":"windows"},
             "tracks":[{"ref":"sc:1","title":"One","artist":"A","duration_ms":1000,"cover_url":"https://c1",
                        "album":{"ref":"scalb:1","title":"LP"}}]}
        """.trimIndent()
        val got = requireNotNull(Elsewhere.parse(bytes(body)))
        assertEquals("sc:2296053116", got.state.ref)
        assertEquals(41000, got.state.positionMs)
        assertEquals(listOf("sc:1", "ym:2"), got.state.queue)
        assertEquals(0, got.state.queueIndex)
        assertEquals(9, got.state.queueTotal)
        assertEquals(1794340534779L, got.updatedAt)
        assertEquals("Мой ПК", got.device.name)
        assertEquals("windows", got.device.platform)
        assertEquals(
            Track(ref = "sc:2296053116", title = "zombie", artist = "cowboyclicker", durationMs = 180000, coverUrl = "https://c"),
            got.currentTrack,
        )
        assertEquals("LP", got.tracks.single().toTrack().album?.title)
    }

    @Test
    fun `skips broken queue cards and keeps the rest`() {
        val body = """{"state":{"ref":"sc:2","queue":["sc:1","sc:2"],"queue_index":1,"queue_total":9},"updated_at":1,"device":{},"tracks":[{"ref":"sc:1","title":"One","album":{"ref":"scalb:1","title":"LP"}},{"ref":5},{"ref":"sc:2","title":"Two"}]}"""
        val got = requireNotNull(Elsewhere.parse(bytes(body)))
        assertEquals(listOf("sc:1", "sc:2"), got.tracks.map { it.ref })
        assertEquals("LP", got.tracks.first().toTrack().album?.title)
    }

    @Test
    fun `old or broken optional fields give nulls instead of failing`() {
        val old = elsewhere()
        assertTrue(old.tracks.isEmpty())
        assertNull(old.state.queue)
        val body = """{"state":{"ref":"sc:1","queue":["sc:1",5],"queue_index":"0","position_ms":"x","track":"y"},"updated_at":1,"device":{},"tracks":"x"}"""
        val broken = requireNotNull(Elsewhere.parse(bytes(body)))
        assertNull(broken.state.queue)
        assertNull(broken.state.queueIndex)
        assertNull(broken.state.positionMs)
        assertNull(broken.state.track)
        assertTrue(broken.tracks.isEmpty())
    }

    @Test
    fun `no content or missing required fields give null`() {
        assertNull(Elsewhere.parse(ByteArray(0)))
        assertNull(Elsewhere.parse(bytes("не json")))
        assertNull(Elsewhere.parse(bytes("""{"state":{"ref":"sc:1"},"device":{}}""")))
        assertNull(Elsewhere.parse(bytes("""{"state":{},"updated_at":1,"device":{}}""")))
        assertNull(Elsewhere.parse(bytes("""{"state":{"ref":"sc:1"},"updated_at":1}""")))
        assertNull(Elsewhere.parse(bytes("""{"state":{"ref":"sc:1"},"updated_at":1,"device":{"name":5}}""")))
    }

    @Test
    fun `device name by platform`() {
        assertEquals("Мой ПК", HomeServerMath.deviceName(Elsewhere.Device("Мой ПК", "windows")))
        assertEquals("Mac mini", HomeServerMath.deviceName(Elsewhere.Device("Mac mini", "macos")))
        assertEquals("Android", HomeServerMath.deviceName(Elsewhere.Device("Pixel", "android")))
        assertEquals("iPhone", HomeServerMath.deviceName(Elsewhere.Device("Phone", "ios")))
        assertEquals("Планшет", HomeServerMath.deviceName(Elsewhere.Device("Планшет", "other")))
    }

    @Test
    fun `desktop fallback applies only to blank names`() {
        for ((platform, fallback) in listOf("macos" to "Mac", "windows" to t("ПК"))) {
            for (name in listOf(null, "", "  \t\n", "\u00a0")) {
                assertEquals(fallback, HomeServerMath.deviceName(Elsewhere.Device(name, platform)))
            }
            val name = "  Гостиная  "
            assertEquals(name, HomeServerMath.deviceName(Elsewhere.Device(name, platform)))
        }
    }

    // --- чарты

    @Test
    fun `parses charts`() {
        val body = """{"updated_at":1,"week":[{"ref":"sc:1","title":"t","artist":"a","cover_url":null,"duration_ms":null,"plays":4,"listeners":2}],"rising":[],"fresh":[]}"""
        val charts = requireNotNull(SonarCharts.parse(bytes(body)))
        assertEquals("sc:1", charts.week.first().toTrack().ref)
        assertEquals(2, charts.week.first().listeners)
        assertEquals(0, charts.week.first().toTrack().durationMs)
        assertTrue(charts.artists.isEmpty() && charts.albums.isEmpty())
    }

    @Test
    fun `parses charts with artists and albums`() {
        val body = """{"week":[],"rising":[],"fresh":[{"ref":"sc:7","title":"t","artist":"a","cover_url":"c","duration_ms":120000,"plays":1,"listeners":1}],
            "artists":[{"name":"A","plays":5,"listeners":2,"cover_url":"c","track_ref":"sc:1"},{"name":"B","plays":1,"listeners":1,"cover_url":null,"track_ref":null}],
            "albums":[{"ref":"ymalb:9","title":"Come Over","artist":"A","cover_url":null,"plays":3,"listeners":1}]}"""
        val charts = requireNotNull(SonarCharts.parse(bytes(body)))
        assertEquals(120000, charts.fresh.single().toTrack().durationMs)
        assertEquals("sc:1", charts.artists.first().trackRef)
        assertNull(charts.artists.last().trackRef)
        assertEquals("ymalb:9", charts.albums.single().ref)
    }

    @Test
    fun `null artists from an old answer mean empty, broken lists fail the whole answer`() {
        assertTrue(requireNotNull(SonarCharts.parse(bytes("""{"week":[],"rising":[],"fresh":[],"artists":null}"""))).artists.isEmpty())
        assertNull(SonarCharts.parse(bytes("""{"week":[],"rising":[]}""")))
        assertNull(SonarCharts.parse(bytes("""{"week":[{"ref":"sc:1"}],"rising":[],"fresh":[]}""")))
        assertNull(SonarCharts.parse(bytes("""{"week":[],"rising":[],"fresh":[],"albums":"x"}""")))
        assertNull(SonarCharts.parse(ByteArray(0)))
    }

    @Test
    fun `artist ref prefers name match`() {
        val track = Track(
            ref = "sc:1", title = "t", artist = "First, Second",
            artists = listOf(ArtistRef("sca:1", "First"), ArtistRef("sca:2", "Second"), ArtistRef("", "Empty")),
        )
        assertEquals("sca:2", HomeServerMath.artistRef(track, " second "))
        assertEquals("sca:1", HomeServerMath.artistRef(track, "Nobody"))
        assertNull(HomeServerMath.artistRef(null, "x"))
        assertNull(HomeServerMath.artistRef(Track(ref = "sc:1", title = "t", artist = "a"), "a"))
    }

    // --- загрузка через ApiClient

    private lateinit var server: MockWebServer
    private lateinit var vault: SessionVault
    private val paths = mutableListOf<String>()
    private val auth = mutableListOf<String?>()

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
        vault = SessionVault(InMemorySecretStore())
        paths.clear()
        auth.clear()
    }

    @After
    fun stop() {
        OfflineFlag.set(false)
        server.close()
    }

    private fun serve(charts: MockResponse, elsewhere: MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += request.url.encodedPath
                auth += request.headers["Authorization"]
                return if (request.url.encodedPath.endsWith("/charts")) charts else elsewhere
            }
        }
    }

    private fun home(offline: () -> Boolean = { false }, signedIn: () -> Boolean = { true }) =
        HomeServer(ApiClient(vault, baseUrl = { server.url("/api").toString() }), signedIn, offline)

    private val chartsBody = """{"week":[{"ref":"sc:1","title":"t","artist":"a","plays":4,"listeners":2}],"rising":[],"fresh":[]}"""
    private val elsewhereBody = """{"state":{"ref":"sc:1","track":{"title":"zombie"}},"updated_at":5,"device":{"platform":"ios"}}"""

    @Test
    fun `load asks charts and elsewhere with the session token`() = runBlocking {
        vault.save("tok-1", """{"login":"ann"}""")
        serve(
            MockResponse.Builder().code(200).body(chartsBody).build(),
            MockResponse.Builder().code(200).body(elsewhereBody).build(),
        )
        val home = home()
        home.load()
        assertEquals(listOf("/api/charts", "/api/player/elsewhere"), paths)
        assertEquals(listOf<String?>("Bearer tok-1", "Bearer tok-1"), auth)
        assertEquals("sc:1", home.charts.value?.week?.single()?.ref)
        assertEquals("sc:1", home.elsewhere.value?.state?.ref)
        home.dismiss(5)
        assertEquals(5L, home.dismissedAt.value)
    }

    @Test
    fun `204 on elsewhere and a failing charts are just no blocks`() = runBlocking {
        vault.save("tok-1", """{"login":"ann"}""")
        serve(MockResponse.Builder().code(500).body("{}").build(), MockResponse.Builder().code(204).build())
        val home = home()
        home.load()
        assertNull(home.charts.value)
        assertNull(home.elsewhere.value)
    }

    @Test
    fun `offline or signed out sends nothing and clears the blocks`() = runBlocking {
        vault.save("tok-1", """{"login":"ann"}""")
        serve(
            MockResponse.Builder().code(200).body(chartsBody).build(),
            MockResponse.Builder().code(200).body(elsewhereBody).build(),
        )
        var offline = false
        val home = home(offline = { offline })
        home.load()
        assertNotNull(home.charts.value)
        assertNotNull(home.elsewhere.value)
        val requests = paths.size

        offline = true
        home.load()
        assertNull(home.charts.value)
        assertNull(home.elsewhere.value)
        assertEquals(requests, paths.size)

        val signedOut = home(signedIn = { false })
        signedOut.load()
        assertNull(signedOut.charts.value)
        assertEquals(requests, paths.size)
    }
}
