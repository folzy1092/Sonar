package com.folzy.sonar.core.providers

import com.folzy.sonar.core.account.NowPush
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * `MusicCore.playable` с резервом на MockWebServer: SoundCloud (`/v2`) не отдаёт полный трек, Яндекс (`/ym`) отдаёт.
 * Те же сценарии, что у `MusicCore+Fallback.swift`: отрывок → двойник, «Играть из», «SoundCloud через Яндекс», резерв выключен.
 */
class MusicCoreFallbackTest {
    private lateinit var server: MockWebServer
    private val paths = CopyOnWriteArrayList<String>()
    private val waiting = CountDownLatch(1)
    private val release = CountDownLatch(1)
    @Volatile private var delayLink = false
    private val secrets = InMemorySecretStore()

    @Volatile
    private var scPolicy = "ALLOW"

    @Volatile
    private var scTrackStatus = 200

    @Volatile
    private var yandexHasTwin = true

    @Volatile
    private var yandexExplicit = false

    @Volatile
    private var yandexPreview = false

    @Volatile
    private var scHasTwin = false

    private val xml =
        "<?xml version=\"1.0\"?><download-info><host>s1.storage.yandex.net</host><path>/rmusic/abc</path><ts>0005f</ts><region>-1</region><s>deadbeef</s></download-info>"
    private val yandexLink = "https://s1.storage.yandex.net/get-mp3/95cd5ceba72fed3875fc62d06e9a219e/0005f/rmusic/abc"

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    paths += path
                    if (path == "/dl" && delayLink) {
                        waiting.countDown()
                        release.await(15, TimeUnit.SECONDS)
                    }
                    return route(path)
                }
            }
            start()
        }
    }

    @After
    fun stop() {
        release.countDown()
        server.close()
    }

    private fun reply(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private fun route(path: String): MockResponse = when (path) {
        "/v2/tracks/9" -> if (scTrackStatus == 200) reply(200, scJson()) else reply(scTrackStatus, "{}")
        "/v2/media/9" -> reply(200, """{"url": "https://cdn.example/9.m3u8"}""")
        "/v2/search/tracks" -> reply(200, """{"collection": [${if (scHasTwin) scJson() else ""}]}""")
        "/ym/search" -> reply(200, yandexSearch())
        "/ym/tracks/77/download-info" ->
            reply(200, """{"result": [{"codec": "mp3", "bitrateInKbps": 320, "preview": $yandexPreview, "downloadInfoUrl": "${server.url("/dl")}"}]}""")
        "/dl" -> reply(200, xml)
        else -> reply(404, "{}")
    }

    private fun base(path: String) = server.url(path).toString().trimEnd('/')

    private fun scJson() =
        """{"id": 9, "title": "Song", "policy": "$scPolicy", "sharing": "public", "streamable": true, "duration": 100000, "track_authorization": "auth",
            "user": {"id": 5, "username": "A"},
            "media": {"transcodings": [{"url": "${base("/v2/media/9")}", "preset": "aac_160k", "snipped": ${scPolicy == "SNIP"},
              "format": {"protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\""}}]}}"""

    private fun yandexSearch(): String {
        val items = if (yandexHasTwin) {
            """{"id": 77, "title": "Song", "durationMs": 100500, "available": true, "contentWarning": "${if (yandexExplicit) "explicit" else ""}", "artists": [{"id": 1, "name": "A"}]}"""
        } else {
            ""
        }
        return """{"result": {"tracks": {"results": [$items]}}}"""
    }

    private fun count(path: String) = paths.count { it == path }

    private fun core(connectYandex: Boolean = true): MusicCore {
        if (connectYandex) {
            secrets.put(
                "service.yandex",
                SonarJson.encodeToString(
                    StoredService.serializer(YandexCreds.serializer()),
                    StoredService(YandexCreds("y0_tok"), ServiceAccount(name = "Ян", uid = "7")),
                ),
            )
        }
        val clients = ServiceClients(
            soundCloud = { SoundCloud(it.clientId, it.oauthToken, apiBase = base("/v2")) },
            yandex = { Yandex(it, baseUrl = base("/ym")) },
            youtube = { YouTube(it, apiBase = base("/yt"), playerUrl = base("/ytp")) },
            youTubeVisitor = { "VISITOR" },
            publicClientId = { "n".repeat(32) },
            landedUrl = { it },
        )
        return MusicCore(secrets, clients, { null }, clockMs = { 1_700_000_000_000L }, ioDispatcher = Dispatchers.Unconfined)
    }

    private val song = Track(ref = "sc:9", title = "Song", artist = "A", durationMs = 100_000)

    private val scStream = StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160")

    @Test
    fun yandexSafeRetryRetainsVerifiedOriginalWithRoundedProviderDuration() = runBlocking<Unit> {
        yandexExplicit = true
        val client = core()
        val selected = Track(ref = "ym:1", title = "Song", artist = "A",
            artists = listOf(com.folzy.sonar.core.model.ArtistRef("yma:1", "A")), durationMs = 100250)
        val first = client.playable(selected, censorYandex = { false })
        assertEquals("ym:77", first.via?.ref)
        val safe = client.playable(selected, fresh = true, safe = true, censorYandex = { false })
        assertEquals("ym:77", safe.via?.ref)
        assertEquals(0, count("/ym/tracks/1/download-info"))
        assertTrue(count("/ym/tracks/77/download-info") >= 1)
    }

    @Test
    fun ownStreamPlaysWithoutFallback() = runBlocking<Unit> {
        val played = core().playable(song)
        assertEquals(scStream, played.source)
        assertTrue(played.playbackSource.original)
        assertNull(played.via)
        assertEquals(0, count("/ym/search"))
    }

    @Test
    fun localAndUnknownTracksSkipFallback() = runBlocking<Unit> {
        assertFailsWith<Exception> { core().playable(Track(ref = "zz:1", title = "x", artist = "y")) }
        assertEquals(0, count("/ym/search"))
    }

    @Test
    fun snippetIsReplacedByFullTrackFromYandex() = runBlocking<Unit> {
        scPolicy = "SNIP"
        val core = core()
        val played = core.playable(song)
        assertEquals(StreamSource.File(yandexLink, "MP3 320 · Яндекс Музыка"), played.source)
        assertTrue(!played.playbackSource.original)
        assertEquals(FallbackVia("ym:77", ServiceID.Ym, ServiceID.Sc, FallbackReason.Preview, YM_77_URL), played.via)
        // замена запомнена: повторный запрос играет её же и не ищет заново
        val searches = count("/ym/search")
        assertEquals(played.via, core.playable(song).via)
        assertEquals(searches, count("/ym/search"))
    }

    @Test
    fun snippetWithoutReplacementPlaysPreview() = runBlocking<Unit> {
        scPolicy = "SNIP"
        yandexHasTwin = false
        val played = core().playable(song)
        assertEquals(scStream, played.source)
        assertTrue(played.preview && !played.playbackSource.original)
        assertNull(played.via)
    }

    @Test
    fun snippetWithYandexNotConnectedPlaysPreview() = runBlocking<Unit> {
        scPolicy = "SNIP"
        val played = core(connectYandex = false).playable(song)
        assertEquals(scStream, played.source)
        assertTrue(played.preview && !played.playbackSource.original)
        assertNull(played.via)
        assertEquals(0, count("/ym/search"))
    }

    @Test
    fun yandexOriginPreviewWithFallbackDisabledNeverResolvesMedia() = runBlocking<Unit> {
        yandexPreview = true
        val core = core()
        core.configure(soundCloudViaYandex = false, fallback = FallbackSettings(enabled = false))
        val error = assertFailsWith<Unplayable> { core.playable(song.copy(ref = "ym:77")) }
        assertEquals(FallbackReason.Preview, error.reason)
        assertNull(error.preview)
        assertEquals(1, count("/ym/tracks/77/download-info"))
        assertEquals(0, count("/dl"))
    }

    @Test
    fun yandexPreviewWithEnabledFallbackCanPlayAuthorizedFullTwin() = runBlocking<Unit> {
        yandexPreview = true
        scHasTwin = true
        val played = core().playable(song.copy(ref = "ym:77"))
        assertEquals(ServiceID.Sc, played.via?.service)
        assertEquals(FallbackReason.Preview, played.via?.reason)
        assertTrue(!played.preview)
        assertEquals(0, count("/dl"))
    }

    @Test
    fun yandexPinWithPreviewOnlyTwinStillAllowsFullOwnSource() = runBlocking<Unit> {
        yandexPreview = true
        val played = core().playable(song, pin = ServiceID.Ym)
        assertEquals(StreamSource.Hls("https://cdn.example/9.m3u8", "AAC 160 · SoundCloud"), played.source)
        assertNull(played.via)
        assertTrue(!played.preview)
        assertEquals(0, count("/dl"))
    }

    @Test
    fun yandexPinDoesNotPlaySoundCloudSnippetWhenTwinIsPreview() = runBlocking<Unit> {
        yandexPreview = true
        scPolicy = "SNIP"
        val error = assertFailsWith<Unplayable> { core().playable(song, pin = ServiceID.Ym) }
        assertEquals(FallbackReason.Preview, error.reason)
        assertEquals(0, count("/dl"))
    }

    @Test
    fun disabledFallbackPlaysPreviewOnly() = runBlocking<Unit> {
        scPolicy = "SNIP"
        val core = core()
        core.configure(soundCloudViaYandex = false, fallback = FallbackSettings(enabled = false))
        val played = core.playable(song)
        assertNull(played.via)
        assertEquals(0, count("/ym/search"))
    }

    @Test
    fun failedStreamFallsBackOnlyForNonNetworkErrors() = runBlocking<Unit> {
        scTrackStatus = 500
        val played = core().playable(song)
        assertEquals(FallbackVia("ym:77", ServiceID.Ym, ServiceID.Sc, FallbackReason.Failed, YM_77_URL), played.via)
    }

    @Test
    fun oldExpiredLinkNeverReplacesNewManualSelection() = runBlocking<Unit> {
        val player = core()
        delayLink = true
        val pin = AtomicReference(ServiceID.Ym)
        val old = async(Dispatchers.Default) {
            player.playable(song, fresh = true, pin = ServiceID.Ym, routeCurrent = { pin.get() == ServiceID.Ym })
        }
        try {
            assertTrue(waiting.await(12, TimeUnit.SECONDS))
            pin.set(ServiceID.Sc)
            val current = player.playable(song, pin = pin.get())
            assertNull(current.via)
            assertEquals("AAC 160 · SoundCloud", current.source.quality)
        } finally {
            release.countDown()
        }
        assertEquals(ServiceID.Ym, old.await().via?.service)
        assertNull(player.fallbackState.route(song.ref))
        assertEquals(ServiceID.Sc, pin.get())
        assertEquals(1, count("/dl"))
        assertEquals(1, count("/v2/media/9"))
    }

    @Test
    fun pinnedServiceGoesFirst() = runBlocking<Unit> {
        val played = core().playable(song, pin = ServiceID.Ym)
        assertEquals(FallbackVia("ym:77", ServiceID.Ym, ServiceID.Sc, FallbackReason.Pinned, YM_77_URL), played.via)
        assertEquals(0, count("/v2/media/9"), "свой поток не трогали")
    }

    @Test
    fun pinnedOwnServiceIsLabeled() = runBlocking<Unit> {
        val played = core().playable(song, pin = ServiceID.Sc)
        assertNull(played.via)
        assertEquals("AAC 160 · SoundCloud", played.source.quality)
    }

    @Test
    fun soundCloudViaYandexPrefersYandexWithoutToast() = runBlocking<Unit> {
        val core = core()
        core.configure(soundCloudViaYandex = true)
        val played = core.playable(song)
        assertEquals(FallbackVia("ym:77", ServiceID.Ym, ServiceID.Sc, FallbackReason.Preferred, YM_77_URL), played.via)
        assertNull(FallbackPlan.toast(played.via))
    }

    @Test
    fun safeModeSkipsSoundCloudViaYandex() = runBlocking<Unit> {
        val core = core()
        core.configure(soundCloudViaYandex = true)
        val played = core.playable(song, safe = true)
        assertEquals(scStream, played.source)
        assertNull(played.via)
    }

    @Test
    fun brokenOwnStreamGoesStraightToReplacement() = runBlocking<Unit> {
        val played = core().playable(song, broken = true)
        assertEquals(FallbackReason.Failed, played.via?.reason)
        assertEquals(ServiceID.Ym, played.via?.service)
    }

    @Test
    fun aliasKeepsReplacementCardUrlForPlayed() = runBlocking<Unit> {
        val core = core()
        val played = core.playable(song, broken = true)
        assertEquals(YM_77_URL, played.via?.url)
        assertEquals(YM_77_URL, core.fallbackState.aliasUrl("sc:9", ServiceID.Ym))
        assertEquals(YM_77_URL, NowPush.played("sc:9", played.via)?.url)
    }

    @Test
    fun fallbackStateKeepsAliasUrlUntilForgotten() {
        val state = FallbackState()
        assertNull(state.aliasUrl("sc:1", ServiceID.Ym))
        state.remember("sc:1", ServiceID.Ym, "ym:2", "https://music.yandex.ru/track/2")
        assertEquals("https://music.yandex.ru/track/2", state.aliasUrl("sc:1", ServiceID.Ym))
        state.remember("sc:3", ServiceID.Ym, "ym:4")
        assertNull(state.aliasUrl("sc:3", ServiceID.Ym), "карточка без ссылки — ссылки нет")
        state.forget("sc:1", ServiceID.Ym)
        assertNull(state.aliasUrl("sc:1", ServiceID.Ym))
    }

    @Test
    fun aliasMemoryRemembersMissAndFound() = runBlocking<Unit> {
        yandexHasTwin = false
        val core = core()
        val wanted = assertNotNull(core.fallbackMatch("sc:9", song))
        assertNull(core.aliasRef("sc:9", wanted, ServiceID.Ym))
        val searches = count("/ym/search")
        assertNull(core.aliasRef("sc:9", wanted, ServiceID.Ym), "«нет» помнится на сеанс")
        assertEquals(searches, count("/ym/search"))
    }

    @Test
    fun playSourcesListsOwnAndFoundTwins() = runBlocking<Unit> {
        val sources = core().playSources(song)
        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym), sources)
        assertEquals(emptyList(), core().playSources(Track(ref = "local:1", title = "x", artist = "y")))
    }

    @Test
    fun yandexTrackTwinIsSearchedOnSoundCloud() = runBlocking<Unit> {
        val core = core()
        val ym = Track(ref = "ym:77", title = "Song", artist = "A", durationMs = 100_000)
        assertTrue(core.canSearch(ServiceID.Sc))
        assertEquals(null, core.aliasRef("ym:77", assertNotNull(core.fallbackMatch("ym:77", ym)), ServiceID.Sc))
        assertEquals(1, count("/v2/search/tracks"))
    }

    @Test
    fun cancellationIsNotSwallowed() {
        val core = core()
        assertFailsWith<CancellationException> {
            runBlocking {
                val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!
                job.cancel()
                core.playable(song)
            }
        }
    }

    private companion object {
        const val YM_77_URL = "https://music.yandex.ru/track/77"
    }
}
