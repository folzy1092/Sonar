package com.folzy.sonar.core.community

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** `CommunityStore` против настоящего ответа сервера (docs/API.md §5а-1). */
class CommunityStoreTest {
    private lateinit var server: MockWebServer
    private var now = 1_000_000L
    private var me = "ann"
    private var offline = false
    private var signedIn = true

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() {
        server.close()
    }

    private fun store(): CommunityStore {
        val vault = SessionVault(InMemorySecretStore())
        vault.save("tok", """{"login":"ann","number":1}""")
        val client = ApiClient(vault, baseUrl = { server.url("/api").toString() }, onSessionEnded = {})
        return CommunityStore(client, isOffline = { offline }, hasSession = { signedIn }, myUsername = { me }, clock = { now })
    }

    private fun ok(body: String, delayMs: Long = 0) =
        MockResponse.Builder().code(200).body(body).apply { if (delayMs > 0) bodyDelay(delayMs, TimeUnit.MILLISECONDS) }.build()

    private fun listenersJson(period: String = "week", scope: String = "all", name: String = "ann") =
        """{"period":"$period","scope":"$scope","updated_at":5,"items":[{"pos":1,"user":{"username":"$name","display_name":"Анна","deep":false},"hours":2.5,"plays":9}],"me":null}"""

    @Test
    fun loadsListenersWithKeyAndQuery() = runBlocking<Unit> {
        server.enqueue(ok(listenersJson("month", "friends")))
        val store = store()

        store.loadListeners(CommunityPeriod.Month, CommunityScope.Friends, 50)

        val loaded = assertNotNull(store.listeners.value)
        assertEquals("ann|month|friends|50", loaded.key)
        assertEquals(loaded.key, store.key(CommunityPeriod.Month, CommunityScope.Friends, 50))
        assertFalse(loaded.failed)
        assertEquals("ann", loaded.data!!.items.single().user.username)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/community/listeners", request.url.encodedPath)
        assertEquals("month", request.url.queryParameter("period"))
        assertEquals("friends", request.url.queryParameter("scope"))
        assertEquals("50", request.url.queryParameter("limit"))
        assertEquals("Bearer tok", request.headers["Authorization"])
    }

    @Test
    fun cachesForAMinuteThenAsksAgain() = runBlocking<Unit> {
        server.enqueue(ok(listenersJson()))
        server.enqueue(ok(listenersJson(name = "bob")))
        val store = store()

        store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10)
        now += CommunityStore.FRESH_FOR_MS - 1
        store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10)
        assertEquals(1, server.requestCount)

        now += 1
        store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10)
        assertEquals(2, server.requestCount)
        assertEquals("bob", store.listeners.value!!.data!!.items.single().user.username)
    }

    @Test
    fun failureMarksFailedWithoutData() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(500).body("""{"error":{"code":"x","message":"y"}}""").build())
        val store = store()

        store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10)

        val loaded = store.listeners.value!!
        assertTrue(loaded.failed)
        assertNull(loaded.data)
        assertEquals("ann|week|all|10", loaded.key)
    }

    @Test
    fun replyForAnotherAccountIsDiscarded() = runBlocking<Unit> {
        server.enqueue(ok(listenersJson(), delayMs = 300))
        val store = store()

        val load = async(start = CoroutineStart.UNDISPATCHED) { store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10) }
        me = "bob" // вошёл другой, пока ответ шёл
        load.await()

        assertNull(store.listeners.value)
    }

    @Test
    fun lateReplyOfEarlierChoiceDoesNotOverrideNewerOne() = runBlocking<Unit> {
        // порядок прихода запросов не гарантирован — ответ выбираем по периоду, неделя отвечает позже
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.queryParameter("period") == "week") ok(listenersJson(period = "week"), delayMs = 300) else ok(listenersJson(period = "month"))
        }
        val store = store()

        val first = async(start = CoroutineStart.UNDISPATCHED) { store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10) }
        store.loadListeners(CommunityPeriod.Month, CommunityScope.All, 10)
        first.await()

        assertEquals("ann|month|all|10", store.listeners.value!!.key)
    }

    @Test
    fun nothingHappensOfflineOrSignedOut() = runBlocking<Unit> {
        val store = store()
        offline = true
        store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10)
        store.loadPlaylists()
        offline = false
        signedIn = false
        store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10)
        store.markSaved("abc")

        assertFalse(store.available)
        assertEquals(0, server.requestCount)
        assertNull(store.listeners.value)
        assertNull(store.playlists.value)
    }

    @Test
    fun loadsPlaylistsOnceAMinute() = runBlocking<Unit> {
        server.enqueue(ok("""{"items":[{"code":"abc","kind":"playlist","title":"Т","track_count":3}]}"""))
        val store = store()

        store.loadPlaylists()
        store.loadPlaylists()

        assertEquals(1, server.requestCount)
        assertEquals(listOf("abc"), store.playlists.value!!.map { it.code })
        val request = server.takeRequest()
        assertEquals("/api/community/playlists", request.url.encodedPath)
        assertEquals("week", request.url.queryParameter("period"))
        assertEquals("12", request.url.queryParameter("limit"))
    }

    @Test
    fun playlistsFailureKeepsOldOrBecomesEmpty() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(502).body("bad gateway").build())
        val store = store()
        store.loadPlaylists()
        assertEquals(emptyList(), store.playlists.value)

        server.enqueue(ok("""{"items":[{"code":"abc"}]}"""))
        now += CommunityStore.FRESH_FOR_MS
        store.loadPlaylists()
        assertEquals(listOf("abc"), store.playlists.value!!.map { it.code })

        server.enqueue(MockResponse.Builder().code(502).body("bad gateway").build())
        now += CommunityStore.FRESH_FOR_MS
        store.loadPlaylists()
        assertEquals(listOf("abc"), store.playlists.value!!.map { it.code })
    }

    @Test
    fun markSavedPostsCleanCode() = runBlocking<Unit> {
        server.enqueue(ok("""{"ok":true,"counted":true}"""))
        val store = store()

        store.markSaved("aB3/../x")

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/share/p/aB3x/saved", request.url.encodedPath)
    }

    @Test
    fun markSavedSwallowsServerError() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(404).body("""{"error":{"code":"not_found","message":"Такой ссылки нет"}}""").build())
        store().markSaved("abc")
        assertEquals(1, server.requestCount)
    }

    @Test
    fun resetAndAccountChangeDropEverything() = runBlocking<Unit> {
        server.enqueue(ok(listenersJson()))
        server.enqueue(ok("""{"items":[{"code":"abc"}]}"""))
        val store = store()
        store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10)
        store.loadPlaylists()

        store.reset()

        assertNull(store.listeners.value)
        assertNull(store.playlists.value)
        // после выхода тот же ключ другого пользователя кэша не находит
        me = "bob"
        server.enqueue(ok(listenersJson(name = "bob")))
        store.loadListeners(CommunityPeriod.Week, CommunityScope.All, 10)
        assertEquals(3, server.requestCount)
        assertEquals("bob|week|all|10", store.listeners.value!!.key)
    }
}
