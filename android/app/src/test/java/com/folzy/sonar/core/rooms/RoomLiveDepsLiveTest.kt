package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.dm.DMLive
import com.folzy.sonar.core.dm.LiveSocket
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Боевые зависимости комнат: разбор ответов, пути, карточки треков, тосты, таймеры; REST — на MockWebServer. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomLiveDepsLiveTest {
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<String>()

    @Volatile
    private var offline = false

    @Volatile
    private var session = true

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.url.encodedPath}"
                bodies += request.body?.utf8().orEmpty()
                return when (request.url.encodedPath) {
                    "/api/rooms" -> if (request.method == "GET") ok(LIST) else MockResponse.Builder().code(201).body(ROOM).build()
                    "/api/config" -> ok("""{"room_limit":{"free":3,"deep":6}}""")
                    "/api/rooms/queue/part" -> ok("""{"part":0,"total":1}""")
                    "/api/rooms/queue/create" -> MockResponse.Builder().code(201).body(ROOM).build()
                    "/api/rooms/r_1/access" -> ok("""{"version":7,"paused":false,"password_required":true}""")
                    "/api/rooms/r_1/enter" -> ok(ROOM)
                    "/api/rooms/r_1/invite" -> ok("""{"sent":true}""")
                    else -> MockResponse.Builder().code(404).body("{}").build()
                }
            }
        }
    }

    @After
    fun stop() {
        server.close()
    }

    private fun ok(body: String) = MockResponse.Builder().code(200).body(body).build()

    private fun deps(
        scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.Job()),
        known: List<Track> = emptyList(),
        services: suspend (List<String>) -> Map<String, Track> = { emptyMap() },
    ): RoomLiveDepsLive {
        val vault = SessionVault(InMemorySecretStore()).also { it.save("tok", """{"login":"me","number":1}""") }
        val client = ApiClient(vault, baseUrl = { server.url("/api").toString() })
        return RoomLiveDepsLive(
            api = { client },
            dm = { error("сокет в этом тесте не нужен") },
            scope = scope,
            username = { "me" },
            hasSession = { session },
            sessionToken = { if (session) "tok" else null },
            knownTracks = { known },
            serviceTracks = services,
            offline = { offline },
        )
    }

    private fun obj(text: String): JsonObject = SonarJson.parseToJsonElement(text).jsonObject

    private fun track(ref: String) = Track(ref = ref, title = "T $ref", artist = "A")

    @Test
    fun accessAndEntryUseBoundClientAndKeepPauseIndependentFromPassword() = runTest {
        val live = deps()
        val access = live.roomAccess("r_1", null)
        assertEquals(RoomAccess(7L, false, true), access)
        live.roomAccess("r_1", access.pause(true))
        live.roomAccess("r_1", access.password(null))
        live.roomAccess("r_1", access.password(" x "))
        assertEquals("r_1", live.enter("r_1", " x ").id)
        assertEquals("GET /api/rooms/r_1/access", requests.first())
        assertEquals("POST /api/rooms/r_1/enter", requests.last())
        assertEquals(obj("""{"version":7,"paused":true}"""), obj(bodies[1]))
        assertEquals(obj("""{"version":7,"password":null}"""), obj(bodies[2]))
        assertEquals(obj("""{"version":7,"password":" x "}"""), obj(bodies[3]))
        assertEquals(obj("""{"password":" x ","transport_version":2}"""), obj(bodies[4]))
        assertTrue(validRoomPassword("𝄞".repeat(128)))
        assertTrue(!validRoomPassword("𝄞".repeat(129)))
        assertTrue(!validRoomPassword(" "))
    }

    // --- чистые функции

    @Test
    fun `list drops a broken room and keeps the rest`() {
        val list = RoomRest.parseList(obj("""{"rooms":[$ROOM,{"id":5},{"nonsense":true}],"invites":[{"room_id":"r_2","from":"ann"},{"from":"x"}]}"""))
        assertTrue(!list.complete)
        assertEquals(listOf("r_1"), list.rooms.map { it.id })
        assertEquals(listOf(RoomInvite("r_2", "ann")), list.invites)
    }

    @Test
    fun `list without rooms and invites is empty`() {
        val list = RoomRest.parseList(obj("{}"))
        assertTrue(!list.complete)
        assertTrue(RoomRest.parseList(obj("""{"rooms":[]}""")).complete)
        assertTrue(list.rooms.isEmpty())
        assertTrue(list.invites.isEmpty())
    }

    @Test
    fun `limit without room_limit or with half of it is null`() {
        assertNull(RoomRest.parseLimit(obj("""{"other":1}""")))
        assertNull(RoomRest.parseLimit(obj("""{"room_limit":{"free":4}}""")))
        assertNull(RoomRest.parseLimit(obj("""{"room_limit":{"free":"4","deep":8}}""")))
        assertEquals(RoomLimit(4, 8), RoomRest.parseLimit(obj("""{"room_limit":{"free":4,"deep":8}}""")))
        assertEquals(RoomLimit(4, 8, true),
            RoomRest.parseLimit(obj("""{"room_limit":{"free":4,"deep":8},"room_blend_version":1}""")))
        for (version in listOf("0", "2", "true", "\"1\"")) {
            assertEquals(RoomLimit(4, 8),
                RoomRest.parseLimit(obj("""{"room_limit":{"free":4,"deep":8},"room_blend_version":$version}""")))
        }
    }

    @Test
    fun `invite path keeps a plain id and refuses a foreign one`() {
        assertEquals("rooms/r_Ab-9/invite", RoomRest.invitePath("r_Ab-9"))
        assertEquals(400, assertFailsWith<ApiError> { RoomRest.invitePath("../x") }.status)
        assertFailsWith<ApiError> { RoomRest.invitePath("") }
    }

    @Test
    fun `request bodies have the keys of the server`() {
        assertEquals("""{"invite":["ann","bob"]}""", SonarJson.encodeToString(JsonObject.serializer(), RoomRest.createBody(listOf("ann", "bob"))))
        assertEquals("""{"invite":[]}""", SonarJson.encodeToString(JsonObject.serializer(), RoomRest.createBody(emptyList())))
        assertEquals("""{"username":"ann"}""", SonarJson.encodeToString(JsonObject.serializer(), RoomRest.inviteBody("ann")))
    }

    @Test
    fun `known tracks answer only what was asked`() {
        val found = RoomTracks.fromKnown(listOf("sc:1", "sc:3"), listOf(track("sc:1"), track("sc:2")))
        assertEquals(setOf("sc:1"), found.keys)
    }

    @Test
    fun `yandex key drops the album`() {
        assertEquals("ym:123", RoomTracks.ymKey("ym:123:456"))
        assertEquals("ym:123", RoomTracks.ymKey("ym:123"))
    }

    // --- зависимости

    @Test
    fun `fetchTracks asks services only for what the phone does not have`() = runTest {
        val asked = mutableListOf<List<String>>()
        val d = deps(known = listOf(track("sc:1")), services = { refs ->
            asked += refs
            refs.associateWith(::track)
        })
        val out = d.fetchTracks(listOf("sc:1", "sc:2"))
        assertEquals(setOf("sc:1", "sc:2"), out.keys)
        assertEquals(listOf(listOf("sc:2")), asked)
        d.fetchTracks(listOf("sc:1"))
        assertEquals(1, asked.size)
    }

    @Test
    fun `usable needs a session and no offline`() {
        val d = deps()
        assertTrue(d.usable())
        offline = true
        assertFalse(d.usable())
        offline = false
        session = false
        assertFalse(d.usable())
        assertEquals("me", d.me())
    }

    @Test
    fun `say puts a toast and dismiss removes only the same one`() {
        val d = deps()
        d.say("первый", emptyList())
        val first = d.toasts.value!!
        d.say("второй", emptyList())
        val second = d.toasts.value!!
        assertEquals("второй", second.text)
        assertTrue(second.id > first.id)
        d.dismissToast(first.id)
        assertEquals(second, d.toasts.value)
        d.dismissToast(second.id)
        assertNull(d.toasts.value)
    }

    @Test
    fun `after fires once on time and cancel stops it`() = runTest {
        val d = deps(scope = TestScope(testScheduler))
        var fired = 0
        d.after(1000) { fired += 1 }
        val cancel = d.after(1000) { fired += 10 }
        cancel()
        advanceTimeBy(999)
        runCurrent()
        assertEquals(0, fired)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, fired)
    }

    @Test
    fun `rest goes through the shared client with the right paths and bodies`() = runTest {
        val d = deps()
        assertEquals(listOf("r_1"), d.list().rooms.map { it.id })
        assertEquals(RoomLimit(3, 6), d.limits())
        assertEquals("r_1", d.create(listOf("ann")).id)
        assertTrue(d.invite("r_1", "ann"))
        assertEquals(
            listOf("GET /api/rooms", "GET /api/config", "POST /api/rooms", "POST /api/rooms/r_1/invite"),
            requests.toList(),
        )
        assertEquals(listOf("", "", """{"invite":["ann"]}""", """{"username":"ann"}"""), bodies.toList())
    }

    @Test
    fun seedUsesSessionBoundQueueEndpointsWithoutLegacyFallback() = runTest {
        val track = track("sc:1")
        val player = PlaybackState(current = track, queue = listOf(track))
        val preview = RoomSeedPreview(RoomSeedOrigin.of(1, RoomGeneration(0, 0), player), player)
        val seed = preview.prepare(RoomSeedChoice.All, 31_000, true, listOf("ann"))
        val d = deps()
        assertEquals("r_1", d.createFromQueue(seed) { true }?.id)
        assertEquals(listOf("POST /api/rooms/queue/part", "POST /api/rooms/queue/create"), requests.toList())
        assertEquals(obj(bodies.first())["request_id"], obj(bodies.last())["request_id"])
        assertEquals("31000", obj(bodies.last())["position_ms"].toString())
    }

    @Test
    fun `offline and signed out refuse before the network`() = runTest {
        val d = deps()
        offline = true
        assertEquals("offline", assertFailsWith<ApiError> { d.list() }.code)
        offline = false
        session = false
        assertEquals("signed_out", assertFailsWith<ApiError> { d.create(emptyList()) }.code)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `keepSocket holds and releases the live socket of the app`() {
        val opened = CopyOnWriteArrayList<LiveSocket>()
        val vault = SessionVault(InMemorySecretStore()).also { it.save("tok", """{"login":"me","number":1}""") }
        val scope = CoroutineScope(kotlinx.coroutines.Job())
        val live = DMLive(
            api = ApiClient(vault, baseUrl = { server.url("/api").toString() }),
            scope = scope,
            me = { "me" },
            token = { "tok" },
            baseUrl = { server.url("/api").toString() },
            offline = MutableStateFlow(false),
            connector = { _, _, _ -> object : LiveSocket {
                override fun send(text: String) = true

                override fun close() = Unit
            }.also { opened += it } },
            startsInForeground = false,
            pollMs = 40,
        )
        val d = RoomLiveDepsLive(
            api = { ApiClient(vault, baseUrl = { server.url("/api").toString() }) },
            dm = { live },
            scope = scope,
            username = { "me" },
            hasSession = { true },
            knownTracks = { emptyList() },
            serviceTracks = { emptyMap() },
        )
        live.start()
        Thread.sleep(150)
        assertTrue(opened.isEmpty())
        d.keepSocket(true)
        val end = System.currentTimeMillis() + 5_000
        while (opened.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertEquals(1, opened.size)
        scope.cancel()
    }

    private companion object {
        const val ROOM = """{"id":"r_1","host":"me","leader":"me","djs":[],"members":[{"username":"me"}],"queue":[],"pos":0,"playing":false,"anchor":{"server_ts_ms":0,"position_ms":0},"rev":1,"closed":false}"""
        const val LIST = """{"rooms":[$ROOM],"invites":[]}"""
    }
}
