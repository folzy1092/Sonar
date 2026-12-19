package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** `myPlaylists` и `playlist(ref)` — JSON плейлистов SoundCloud и Яндекса строками, сеть — MockWebServer (как в `MusicCoreTest`). */
class MusicCorePlaylistsTest {
    private lateinit var server: MockWebServer
    private val paths = CopyOnWriteArrayList<String>()
    private val secrets = InMemorySecretStore()

    @Volatile
    private var handler: (String) -> MockResponse = { reply(404, "{}") }

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    paths += path
                    return handler(path)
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

    private fun base(path: String) = server.url(path).toString().trimEnd('/')

    private fun core() = MusicCore(
        secrets,
        ServiceClients(
            soundCloud = { SoundCloud(it.clientId, it.oauthToken, apiBase = base("/v2")) },
            yandex = { Yandex(it, baseUrl = base("/ym")) },
            youtube = { YouTube(it, apiBase = base("/yt"), playerUrl = base("/ytp")) },
            youTubeVisitor = { "VISITOR" },
            publicClientId = { "n".repeat(32) },
        ),
        ioDispatcher = Dispatchers.Unconfined,
    )

    private fun seedSoundCloud(token: String? = "tok", uid: String? = "42") = secrets.put(
        "service.soundcloud",
        SonarJson.encodeToString(
            StoredService.serializer(SoundCloudCreds.serializer()),
            StoredService(SoundCloudCreds("o".repeat(32), token), ServiceAccount(name = "Ян", uid = uid)),
        ),
    )

    private fun seedYandex(uid: String? = "7") = secrets.put(
        "service.yandex",
        SonarJson.encodeToString(
            StoredService.serializer(YandexCreds.serializer()),
            StoredService(YandexCreds("y0_tok"), ServiceAccount(name = "Ян", uid = uid)),
        ),
    )

    private val scTrack = """{"id": 1, "title": "T1", "policy": "ALLOW", "user": {"id": 5, "username": "U"}}"""

    @Test
    fun noConnectedServicesMeansNoPlaylistsAndNoRequests() = runBlocking {
        val snapshot = core().myPlaylists()
        assertEquals(emptyList(), snapshot.playlists)
        assertTrue(snapshot.failures.isEmpty())
        assertTrue(paths.isEmpty())
    }

    @Test
    fun soundCloudWithoutTokenOrUidGivesNothing() = runBlocking {
        seedSoundCloud(token = null)
        assertEquals(emptyList(), core().myPlaylists().playlists)
        secrets.remove("service.soundcloud")
        seedSoundCloud(uid = null)
        assertEquals(emptyList(), MusicCore(secrets, ioDispatcher = Dispatchers.Unconfined).myPlaylists().playlists)
    }

    @Test
    fun soundCloudPlaylistsAreParsedAndEntriesWithoutIdOrTitleDropped() = runBlocking {
        seedSoundCloud()
        handler = { path ->
            if (path == "/v2/users/42/playlists_without_albums") {
                reply(
                    200,
                    """{"collection": [
                        {"id": 1, "title": "Дорога", "track_count": 12, "artwork_url": "https://i1.sndcdn.com/a-large.jpg", "user": {"username": "folzy"}},
                        {"title": "без id"}, {"id": 3}, {"id": 4, "title": "Пусто", "user": {}}
                    ]}""",
                )
            } else {
                reply(404, "{}")
            }
        }

        val list = core().myPlaylists().playlists

        assertEquals(listOf("scpl:likes", "scpl:1", "scpl:4"), list.map { it.ref })
        assertEquals("Лайки SoundCloud", list[0].title)
        assertEquals("Ян", list[0].owner)
        assertEquals(12, list[1].trackCount)
        assertEquals("folzy", list[1].owner)
        assertEquals("https://i1.sndcdn.com/a-t500x500.jpg", list[1].coverUrl)
        assertEquals("", list[2].owner)
    }

    @Test
    fun yandexPlaylistsHideLikesUnderAnyKind() = runBlocking {
        seedYandex()
        handler = { path ->
            if (path == "/ym/users/7/playlists/list") {
                reply(
                    200,
                    """{"result": [
                        {"uid": 7, "kind": 3, "title": "Мне нравится"}, {"uid": 7, "kind": 1001, "title": "Мне нравится"},
                        {"uid": 7, "kind": 1002, "title": "Road", "trackCount": 5, "owner": {"name": "Ян"}}
                    ]}""",
                )
            } else {
                reply(404, "{}")
            }
        }

        val list = core().myPlaylists().playlists

        assertEquals(listOf("ympl:likes", "ympl:7:1002"), list.map { it.ref })
        assertEquals(5, list[1].trackCount)
    }

    @Test
    fun failureOfOneServiceKeepsTheOther() = runBlocking {
        seedSoundCloud()
        seedYandex()
        handler = { path ->
            if (path.startsWith("/ym/")) {
                reply(200, """{"result": [{"uid": 7, "kind": 5, "title": "Road"}]}""")
            } else {
                reply(500, "{}")
            }
        }

        val snapshot = core().myPlaylists()
        assertEquals(listOf("scpl:likes", "ympl:likes", "ympl:7:5"), snapshot.playlists.map { it.ref })
        assertEquals(setOf(ServiceID.Sc), snapshot.failures.keys)
        assertTrue(snapshot.failures.getValue(ServiceID.Sc).contains("500"))
    }

    @Test
    fun successfulEmptyAccountLibraryHasOnlyLikesAndNoFailure() = runBlocking {
        seedSoundCloud()
        handler = { path ->
            if (path == "/v2/users/42/playlists_without_albums") reply(200, """{"collection": []}""")
            else reply(404, "{}")
        }

        val snapshot = core().myPlaylists()
        assertEquals(listOf("scpl:likes"), snapshot.playlists.map { it.ref })
        assertTrue(snapshot.failures.isEmpty())
    }

    @Test
    fun yandexPlaylistOpensByUidAndKind() = runBlocking {
        seedYandex()
        handler = { path ->
            if (path == "/ym/users/7/playlists/1002") {
                reply(
                    200,
                    """{"result": {"uid": 7, "kind": 1002, "title": "Road", "owner": {"name": "Ян"}, "tracks": [
                        {"id": 1, "track": {"id": 1, "title": "A", "artists": [{"id": 2, "name": "N"}]}}]}}""",
                )
            } else {
                reply(404, "{}")
            }
        }

        val page = core().playlist("ympl:7:1002")

        assertEquals("ympl:7:1002", page.head.ref)
        assertEquals("Road", page.head.title)
        assertEquals(listOf("ym:1"), page.tracks.map { it.ref })
    }

    @Test
    fun yandexLikesNeedAConnectedYandex() = runBlocking {
        val error = assertFailsWith<ServiceError> { core().playlist("ympl:likes") }
        assertEquals("Яндекс Музыка не подключена — открой Профиль → Сервисы", error.message)
        assertTrue(paths.isEmpty())
    }

    @Test
    fun yandexPlaylistWithoutConnectedServiceIsAnError() = runBlocking {
        val error = assertFailsWith<ServiceError> { core().playlist("ympl:7:1002") }
        assertEquals("Яндекс Музыка не подключена — открой Профиль → Сервисы", error.message)
    }

    @Test
    fun soundCloudPlaylistWithoutTitleIsNotFound() = runBlocking {
        handler = { path ->
            if (path == "/v2/playlists/9") reply(200, """{"id": 9, "tracks": [$scTrack]}""") else reply(404, "{}")
        }

        val error = assertFailsWith<ServiceError> { core().playlist("scpl:9") }

        assertEquals("SoundCloud: плейлист не найден", error.message)
    }

    @Test
    fun spotifyPlaylistWithoutConnectedServiceIsAnError() = runBlocking {
        assertEquals(Spotify.NOT_CONNECTED, assertFailsWith<ServiceError> { core().playlist("sppl:4cOdK2wGLETKBW3PvgPWqT") }.message)
        assertNull(paths.firstOrNull())
    }
}
