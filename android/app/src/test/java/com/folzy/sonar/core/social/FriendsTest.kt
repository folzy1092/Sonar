package com.folzy.sonar.core.social

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Друзья на Android — те же правила, что `FriendsTests.swift` и ПК `friends-core.test.ts`. */
class FriendsCoreTest {
    private fun rel(kind: FriendRelation.Kind, can: Boolean? = null) = FriendRelation(kind, "fr_1", 0, can)

    @Test
    fun relationButton() {
        assertEquals(RelationAction.Send, FriendsCore.button(rel(FriendRelation.Kind.None, true))?.action)
        assertNull(FriendsCore.button(rel(FriendRelation.Kind.None, false))?.action)
        assertEquals("Не принимает заявки", FriendsCore.button(rel(FriendRelation.Kind.None, false))?.label)
        assertEquals("Запрос отправлен", FriendsCore.button(rel(FriendRelation.Kind.PendingOut))?.label)
        assertEquals(RelationAction.Accept, FriendsCore.button(rel(FriendRelation.Kind.PendingIn))?.action)
        assertEquals("В друзьях", FriendsCore.button(rel(FriendRelation.Kind.Friend))?.label)
        assertEquals(RelationAction.Unblock, FriendsCore.button(rel(FriendRelation.Kind.Blocked))?.action)
        assertNull(FriendsCore.button(rel(FriendRelation.Kind.Me)))
        assertNull(FriendsCore.button(null))
        assertTrue(assertNotNull(FriendsCore.button(rel(FriendRelation.Kind.None))).primary)
    }

    @Test
    fun livePosition() {
        val np = FriendNowTrack("sc:1", "t", "a", null, null, 1000, 10_000)
        assertEquals(3500L, FriendsCore.livePosition(np, serverNow = 12_000, elapsedMs = 500))
        assertEquals(2000L, FriendsCore.livePosition(np.copy(durationMs = 2000), serverNow = 12_000))
        // часы сервера отстали от снимка — назад не уходим
        assertEquals(1000L, FriendsCore.livePosition(np, serverNow = 5000, elapsedMs = -7))
    }

    @Test
    fun decodeRelationAndNick() {
        val r = SonarJson.decodeFromString(FriendRelation.serializer(), """{"relation":"pending_in","request_id":"fr_x","mutual":2}""")
        assertEquals(FriendRelation.Kind.PendingIn, r.relation)
        assertEquals(2, r.mutual)
        val me = SonarJson.decodeFromString(FriendRelation.serializer(), """{"relation":"self","request_id":null,"mutual":null}""")
        assertEquals(FriendRelation.Kind.Me, me.relation)
        assertEquals("dasha.k", FriendsCore.cleanNick(" @Dasha.K "))
    }

    @Test
    fun validNickFollowsServerLoginRules() {
        assertTrue(FriendsCore.validNick("@Dasha_k.1"))
        assertFalse(FriendsCore.validNick("ab"))
        assertFalse(FriendsCore.validNick("a".repeat(33)))
        assertFalse(FriendsCore.validNick("../x"))
        assertFalse(FriendsCore.validNick("кот12"))
    }

    @Test
    fun sharedArtistDecodingRequiresARealVerifiedRef() {
        val json = """{"percent":50,"level":"some","artists":[{"name":"old"},{"name":"old id","ref":"sca:8"},{"name":"verified","ref":"sca:8","ref_verified":true,"avatar_url":"https://img.example/photo","cover_url":"https://img.example/cover"},{"name":"bad","ref":"sca:8/other","ref_verified":true}],"tracks":[]}"""
        val tiles = SonarJson.decodeFromString(ServerTaste.serializer(), json).artists.map { it.tile() }
        assertEquals(listOf(null,null,"sca:8",null), tiles.map { it.verifiedRef })
        assertEquals("https://img.example/photo", tiles[2].avatarUrl)
        assertEquals("https://img.example/cover", tiles[2].coverUrl)
    }

    @Test
    fun decodesProfileFromServer() {
        val profile = SonarJson.decodeFromString(
            FriendProfile.serializer(),
            """{"username":"k","display_name":"К","now_playing":{"ref":"sc:1","title":"T","artist":"A"},"likes":null,""" +
                """"top_artists":[{"name":"X","ref":null,"avatar_url":"","cover_url":"https://c/x.jpg","plays":3}],"deep":true}""",
        )
        assertNull(profile.likes)
        assertEquals("sc:1", profile.nowPlaying?.track?.ref)
        assertEquals("https://c/x.jpg", profile.topArtists?.first()?.imageUrl)
        assertEquals(true, profile.deep)
        assertNull(FriendProfile.Now(ref = "", title = "T", artist = "A").track)
    }
}

class FriendsStoreTest {
    private class FakeApi : FriendsApi {
        val calls = mutableListOf<String>()
        var failing = false
        var friendList = listOf(FriendMember("kostya", "Костя"))
        var pending = PendingRequests(
            listOf(FriendRequest("fr_1", FriendMember("mira"), 5)),
            emptyList(),
        )
        var nowBody = FriendsNowBody(1000, listOf(FriendNow(FriendMember("kostya"), FriendNowTrack("sc:1", "T", "A", null, null, 10, 900))))
        var tasteBody: ServerTaste? = null

        private fun record(call: String) {
            calls += call
            if (failing) throw ApiError(500, "boom", "Сервер Sonar ответил ошибкой")
        }

        override suspend fun friends(): List<FriendMember> = friendList.also { record("friends") }
        override suspend fun requests(): PendingRequests = pending.also { record("requests") }
        override suspend fun now(): FriendsNowBody = nowBody.also { record("now") }
        override suspend fun search(query: String): List<FriendMember> = friendList.also { record("search:$query") }
        override suspend fun relation(username: String): FriendRelation =
            FriendRelation(FriendRelation.Kind.Friend).also { record("relation:$username") }
        override suspend fun send(username: String) = record("send:$username")
        override suspend fun accept(requestId: String) = record("accept:$requestId")
        override suspend fun decline(requestId: String) = record("decline:$requestId")
        override suspend fun remove(username: String) = record("remove:$username")
        override suspend fun block(username: String) = record("block:$username")
        override suspend fun unblock(username: String) = record("unblock:$username")
        override suspend fun preview(viewer: ProfileViewer): FriendProfile? = null
        override suspend fun previewLikes(viewer: ProfileViewer, after: Int) = FriendLikesPage(0)
        override suspend fun profile(username: String): FriendProfile = FriendProfile(username).also { record("profile:$username") }
        override suspend fun likes(username: String, after: Int): FriendLikesPage = FriendLikesPage(0).also { record("likes:$username:$after") }
        override suspend fun taste(username: String): ServerTaste? = tasteBody.also { record("taste:$username") }
    }

    private val api = FakeApi()
    private var offline = false
    private var session = true
    private var time = 5_000L
    private val store = FriendsStore(api, isOffline = { offline }, hasSession = { session }, clock = { time })

    @Test
    fun refreshFillsListAndRequests() = runBlocking<Unit> {
        assertNull(store.list.value)
        store.refresh()
        assertEquals(listOf("kostya"), store.list.value?.map { it.username })
        assertEquals(listOf("fr_1"), store.incoming.value.map { it.id })
        assertTrue(store.outgoing.value.isEmpty())
    }

    @Test
    fun failedRefreshKeepsPreviousValues() = runBlocking<Unit> {
        store.refresh()
        api.failing = true
        store.refresh()
        assertEquals(1, store.list.value?.size)
        assertEquals(1, store.incoming.value.size)
    }

    @Test
    fun failedRefreshRaisesListFailedAndNextSuccessClearsIt() = runBlocking<Unit> {
        api.failing = true
        store.refresh()
        assertTrue(store.listFailed.value)
        assertNull(store.list.value)
        api.failing = false
        store.refresh()
        assertFalse(store.listFailed.value)
        assertEquals(listOf("kostya"), store.list.value?.map { it.username })
    }

    @Test
    fun roomListRetryDoesNotWaitForRequestsOrDiscardCachedFriends() = runBlocking<Unit> {
        val api = FakeApi()
        val store = FriendsStore(api, isOffline = { false }, hasSession = { true })
        store.refreshList()
        assertEquals(listOf("friends"), api.calls)
        assertEquals(api.friendList, store.list.value)
        assertTrue(store.incoming.value.isEmpty())

        api.failing = true
        store.refreshList()
        assertTrue(store.listFailed.value)
        assertEquals(api.friendList, store.list.value)

        api.failing = false
        api.friendList = emptyList()
        store.refreshList()
        assertFalse(store.listFailed.value)
        assertEquals(emptyList(), store.list.value)
        assertEquals(listOf("friends", "friends", "friends"), api.calls)
    }

    @Test
    fun resetClearsListFailed() = runBlocking<Unit> {
        api.failing = true
        store.refresh()
        store.reset()
        assertFalse(store.listFailed.value)
    }

    @Test
    fun searchIsNullOnServerErrorAndListOnSuccess() = runBlocking<Unit> {
        assertEquals(listOf("kostya"), store.search("ко")?.map { it.username })
        api.failing = true
        assertNull(store.search("ко"))
    }

    @Test
    fun signedOutOrOfflineMeansQuietlyEmptyWithoutRequests() = runBlocking<Unit> {
        store.refresh()
        offline = true
        store.refresh()
        assertEquals(emptyList(), store.search("ко"))
        assertNull(store.profile("kostya"))
        assertNull(store.taste("kostya"))
        store.loadNow()
        assertTrue(store.now.value.isEmpty())
        offline = false
        session = false
        store.refresh()
        assertEquals(listOf("friends", "requests"), api.calls)
    }

    @Test
    fun loadNowStoresServerClockAndPositionGrows() = runBlocking<Unit> {
        store.loadNow()
        val track = assertNotNull(store.now.value.single().nowPlaying)
        // снимок 10 мс на 900 по часам сервера; ответ пришёл на 1000 → 10 + 100; у нас прошло ещё 400 мс
        assertEquals(110L, store.position(track, nowMs = time))
        assertEquals(510L, store.position(track, nowMs = time + 400))
    }

    @Test
    fun changedPeerIsGoneEvenWhenRefreshFails() = runBlocking<Unit> {
        val request = FriendRequest("fr", FriendMember("kostya"), 5)
        api.pending = PendingRequests(listOf(request), listOf(request))
        store.refresh()
        store.loadNow()
        store.contactChanged("kostya")
        api.failing = true
        store.refresh()
        store.loadNow()
        assertEquals(emptyList(), store.list.value)
        assertTrue(store.incoming.value.isEmpty() && store.outgoing.value.isEmpty())
        assertTrue(store.now.value.isEmpty())
        assertEquals(FriendsStore.NowClock(), store.nowClock.value)
    }

    @Test
    fun lateSearchAndActionIgnoreASecondLoginUnderTheSameName() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val waiting = object : FriendsApi by api {
            override suspend fun search(query: String) = gate.await().let { listOf(FriendMember("old")) }
            override suspend fun block(username: String) = gate.await()
        }
        var owner = 1L
        val guarded = FriendsStore(waiting, { false }, { true }, ownerGeneration = { owner },
            onContactChanged = { error("Событие уже другого аккаунта") })
        val search = launch(start = CoroutineStart.UNDISPATCHED) { guarded.search("old"); error("Старый ответ") }
        val action = launch(start = CoroutineStart.UNDISPATCHED) { guarded.block("old"); error("Старая операция") }
        owner += 2
        gate.complete(Unit)
        search.join()
        action.join()
        assertTrue(search.isCancelled && action.isCancelled)
    }

    @Test
    fun resetClearsEverything() = runBlocking<Unit> {
        store.refresh()
        store.loadNow()
        store.reset()
        assertNull(store.list.value)
        assertTrue(store.incoming.value.isEmpty() && store.now.value.isEmpty())
        assertEquals(FriendsStore.NowClock(), store.nowClock.value)
    }

    /** Ответ приходит, когда тест разрешит (`release`), — выход случается «посреди» запроса. */
    private class GatedApi(private val gate: CompletableDeferred<Unit>) : FriendsApi by FakeApi() {
        override suspend fun friends(): List<FriendMember> = gate.await().let { listOf(FriendMember("old")) }
        override suspend fun requests(): PendingRequests = PendingRequests(listOf(FriendRequest("fr_old", FriendMember("old"), 1)), emptyList())
        override suspend fun now(): FriendsNowBody = gate.await().let { FriendsNowBody(1, listOf(FriendNow(FriendMember("old"), null))) }
    }

    @Test
    fun refreshAnsweredAfterResetDoesNotBringOldFriendsBack() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val gated = FriendsStore(GatedApi(gate), isOffline = { false }, hasSession = { true }, clock = { time })
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { gated.refresh() }
        gated.reset()
        gate.complete(Unit)
        pending.join()
        assertNull(gated.list.value)
        assertTrue(gated.incoming.value.isEmpty())
    }

    @Test
    fun loadNowAnsweredAfterResetDoesNotBringOldFriendsBack() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val gated = FriendsStore(GatedApi(gate), isOffline = { false }, hasSession = { true }, clock = { time })
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { gated.loadNow() }
        gated.reset()
        gate.complete(Unit)
        pending.join()
        assertTrue(gated.now.value.isEmpty())
        assertEquals(FriendsStore.NowClock(), gated.nowClock.value)
    }

    @Test
    fun actionsRefreshListsAfterwardsExceptUnblock() = runBlocking<Unit> {
        store.accept("fr_1")
        assertEquals(listOf("accept:fr_1", "friends", "requests"), api.calls)
        api.calls.clear()
        store.unblock("x")
        assertEquals(listOf("unblock:x"), api.calls)
        api.calls.clear()
        store.send("mira")
        store.decline("fr_2")
        store.remove("kostya")
        store.block("kostya")
        assertEquals(listOf("send:mira", "decline:fr_2", "remove:kostya", "block:kostya"), api.calls.filter { !it.startsWith("friends") && it != "requests" })
    }

    @Test
    fun actionsOfflineAndSignedOutFailWithTexts() {
        offline = true
        assertEquals(SocialErrors.OFFLINE, assertFailsWith<ApiError> { runBlocking { store.send("mira") } }.message)
        offline = false
        session = false
        assertEquals(SocialErrors.SIGNED_OUT, assertFailsWith<ApiError> { runBlocking { store.accept("fr_1") } }.message)
        assertEquals(SocialErrors.SIGNED_OUT, assertFailsWith<ApiError> { runBlocking { store.relation("mira") } }.message)
        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun serverErrorFromActionPassesThroughWithoutRefresh() {
        api.failing = true
        assertEquals(500, assertFailsWith<ApiError> { runBlocking { store.send("mira") } }.status)
        assertEquals(listOf("send:mira"), api.calls)
    }

    @Test
    fun tasteIsNullWhenServerHasNothingToCompare() = runBlocking<Unit> {
        assertNull(store.taste("kostya"))
        api.tasteBody = ServerTaste(71, "similar")
        assertEquals(71, store.taste("kostya")?.percent)
        api.failing = true
        assertNull(store.taste("kostya"))
    }
}

/** Настоящие запросы друзей: путь, метод, тело (docs/API.md «Друзья»). */
class ApiFriendsTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() {
        server.close()
    }

    private fun api(): ApiFriends {
        val vault = SessionVault(InMemorySecretStore())
        vault.save("tok", """{"login":"ann","number":1}""")
        return ApiFriends(ApiClient(vault, baseUrl = { server.url("/api").toString() }, onSessionEnded = {}))
    }

    private fun json(body: String) = MockResponse.Builder().code(200).body(body).build()

    @Test
    fun previewHasNoViewerIdentityAndNoOwnerFallback() = runBlocking<Unit> {
        val api = api()
        val store = FriendsStore(api, { false }, { true })
        server.enqueue(json("""{"username":"ann","showcase":[],"last_played":{"track":{"title":"A","artist":"B"},"at":5}}"""))
        val guest = store.preview(ProfileViewer.Guest, "ann")!!
        assertEquals("A", guest.lastPlayed?.track?.title)
        assertNull(guest.likes)
        val request = server.takeRequest()
        assertEquals("/api/friends/preview/guest", request.url.encodedPath)
        assertNull(request.url.query)
        assertEquals("Bearer tok", request.headers["Authorization"])
        server.enqueue(json("""{"username":"ann","likes":{"count":2,"tracks":[{"ref":"sc:1","title":"A","artist":"B"}]}}"""))
        assertEquals(2, store.preview(ProfileViewer.Friend, "ann")!!.likes!!.count)
        assertEquals("/api/friends/preview/friend", server.takeRequest().url.encodedPath)
        server.enqueue(json("""{"count":2,"tracks":[{"ref":"sc:2","title":"C","artist":"D"}],"next":null}"""))
        assertEquals("C", store.previewLikes(ProfileViewer.Friend, 1).tracks.single().title)
        val page = server.takeRequest()
        assertEquals("/api/friends/preview/friend/likes", page.url.encodedPath)
        assertEquals("after=1", page.url.query)
        server.enqueue(json("""{"visible":false}"""))
        assertNull(store.preview(ProfileViewer.Blocked, "ann"))
        assertEquals("/api/friends/preview/blocked", server.takeRequest().url.encodedPath)
        assertFailsWith<ApiError> { store.previewLikes(ProfileViewer.Blocked, 0) }
        assertEquals(4, server.requestCount)
    }

    @Test
    fun previewRejectsWrongAccountAndUnexpectedProjections() = runBlocking<Unit> {
        val store = FriendsStore(api(), { false }, { true })
        server.enqueue(json("""{"username":"old"}"""))
        assertFailsWith<ApiError> { store.preview(ProfileViewer.Guest, "ann") }
        server.enqueue(json("""{"username":"ann","private":["likes"]}"""))
        assertFailsWith<ApiError> { store.preview(ProfileViewer.Friend, "ann") }
        server.enqueue(json("""{"visible":false,"username":"ann"}"""))
        assertFailsWith<ApiError> { store.preview(ProfileViewer.Blocked, "ann") }
        server.enqueue(MockResponse.Builder().code(404).build())
        assertFailsWith<ApiError> { store.previewLikes(ProfileViewer.Guest, 1) }
    }

    @Test
    fun searchMarksOnlyPeersIBlocked() = runBlocking<Unit> {
        server.enqueue(json("""{"users":[{"username":"mira","blocked":true},{"username":"ann"}]}"""))
        val found = api().search("mi")
        assertTrue(found.first().blocked)
        assertFalse(found.last().blocked)
    }

    @Test
    fun listAndRequestsAreParsed() = runBlocking<Unit> {
        server.enqueue(json("""{"friends":[{"username":"k","display_name":"К","avatar_url":null,"since":1}]}"""))
        server.enqueue(json("""{"incoming":[{"id":"fr_1","user":{"username":"m","display_name":"М","avatar_url":null},"created_at":3}],"outgoing":[]}"""))
        assertEquals(listOf("k"), api().friends().map { it.username })
        val requests = api().requests()
        assertEquals("fr_1", requests.incoming.single().id)
        assertEquals("/api/friends", server.takeRequest().url.encodedPath)
        val second = server.takeRequest()
        assertEquals("/api/friends/requests", second.url.encodedPath)
        assertEquals("Bearer tok", second.headers["Authorization"])
    }

    @Test
    fun sendPostsCleanedNickAndActionsUseRightPaths() = runBlocking<Unit> {
        repeat(5) { server.enqueue(MockResponse.Builder().code(204).build()) }
        val api = api()
        api.send(" @Mira ")
        api.accept("fr_1")
        api.decline("fr_2")
        api.remove("Kostya")
        api.block("kostya")
        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("/api/friends/requests", sent.url.encodedPath)
        assertTrue(sent.body!!.utf8().contains("\"username\":\"mira\""))
        assertEquals("/api/friends/requests/fr_1/accept", server.takeRequest().url.encodedPath)
        assertEquals("/api/friends/requests/fr_2/decline", server.takeRequest().url.encodedPath)
        val removed = server.takeRequest()
        assertEquals("DELETE", removed.method)
        assertEquals("/api/friends/kostya", removed.url.encodedPath)
        assertEquals("/api/users/kostya/block", server.takeRequest().url.encodedPath)
    }

    @Test
    fun nowIsParsedWithServerClockAndOptionalFields() = runBlocking<Unit> {
        server.enqueue(
            json(
                """{"now":99,"friends":[{"user":{"username":"k","display_name":"К","avatar_url":null},""" +
                    """"now_playing":{"ref":"sc:1","title":"T","artist":"A","cover_url":null,"duration_ms":null,"position_ms":5,"updated_at":7},""" +
                    """"presence":{"online":true,"seen_at":1},"device":"android"},{"user":{"username":"m"},"now_playing":null,"device":null}]}""",
            ),
        )
        val body = api().now()
        assertEquals(99L, body.now)
        assertEquals(5L, body.friends[0].nowPlaying?.positionMs)
        assertEquals("android", body.friends[0].device)
        assertNull(body.friends[1].nowPlaying)
        assertEquals("/api/friends/now", server.takeRequest().url.encodedPath)
    }

    @Test
    fun searchAndLikesSendQueries() = runBlocking<Unit> {
        server.enqueue(json("""{"users":[{"username":"k"}]}"""))
        server.enqueue(json("""{"count":120,"tracks":[{"ref":"sc:1","title":"T","artist":"A","cover_url":null,"duration_ms":null}],"next":100}"""))
        val api = api()
        assertEquals(listOf("k"), api.search("ко").map { it.username })
        assertEquals("ко", server.takeRequest().url.queryParameter("q"))
        val page = api.likes("@Kostya", after = -5)
        assertEquals(100, page.next)
        assertEquals(1, page.tracks.size)
        val request = server.takeRequest()
        assertEquals("/api/public/users/kostya/likes", request.url.encodedPath)
        assertEquals("0", request.url.queryParameter("after"))
        assertEquals("50", request.url.queryParameter("limit"))
    }

    @Test
    fun relationAndProfilePaths() = runBlocking<Unit> {
        server.enqueue(json("""{"relation":"none","request_id":null,"mutual":null,"can_request":false}"""))
        server.enqueue(json("""{"username":"kostya","display_name":"К","likes":null}"""))
        val api = api()
        assertEquals(false, api.relation("kostya").canRequest)
        assertEquals("/api/users/kostya/relation", server.takeRequest().url.encodedPath)
        assertEquals("kostya", api.profile("kostya").username)
        assertEquals("/api/public/users/kostya", server.takeRequest().url.encodedPath)
    }

    @Test
    fun tasteReturnsNullOn204AndParsesBody() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(204).build())
        server.enqueue(json("""{"percent":88,"level":"very","user":{"username":"k"},"artists":[{"name":"A","ref":null,"avatar_url":null,"plays":3}],"tracks":[{"ref":"sc:1","title":"T","artist":"A"}]}"""))
        val api = api()
        assertNull(api.taste("kostya"))
        val taste = assertNotNull(api.taste("kostya"))
        assertEquals(88, taste.percent)
        assertEquals(listOf("A"), taste.artists.map { it.name })
        assertEquals("sc:1", taste.tracks.single().ref)
        assertEquals("/api/users/kostya/taste", server.takeRequest().url.encodedPath)
    }

    @Test
    fun badNickIsRejectedBeforeAnyRequest() {
        val api = api()
        assertFailsWith<ApiError> { runBlocking { api.relation("../x") } }
        assertFailsWith<ApiError> { runBlocking { api.remove("a/b") } }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun collabInviteSyncsAroundRequest() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(204).build())
        server.enqueue(MockResponse.Builder().code(204).build())
        val order = mutableListOf<String>()
        val vault = SessionVault(InMemorySecretStore())
        vault.save("tok", """{"login":"ann","number":1}""")
        val collab = CollabClient(
            ApiClient(vault, baseUrl = { server.url("/api").toString() }, onSessionEnded = {}),
            hasSession = { true },
            syncNow = { order += "sync" },
        )
        collab.invite("pl_1", "kostya")
        collab.leave("pl_1", "@Kostya")
        assertEquals(listOf("sync", "sync", "sync"), order)
        val invite = server.takeRequest()
        assertEquals("/api/playlists/pl_1/collaborators", invite.url.encodedPath)
        assertTrue(invite.body!!.utf8().contains("\"username\":\"kostya\""))
        val leave = server.takeRequest()
        assertEquals("DELETE", leave.method)
        assertEquals("/api/playlists/pl_1/collaborators/kostya", leave.url.encodedPath)
    }

    @Test
    fun badIdsInPathNeverReachTheServer() = runBlocking<Unit> {
        val vault = SessionVault(InMemorySecretStore())
        vault.save("tok", """{"login":"ann","number":1}""")
        val client = ApiClient(vault, baseUrl = { server.url("/api").toString() }, onSessionEnded = {})
        val api = ApiFriends(client)
        val collab = CollabClient(client, hasSession = { true }, syncNow = { })
        assertFailsWith<ApiError> { api.accept("../x") }
        assertFailsWith<ApiError> { api.decline("fr/1") }
        assertFailsWith<ApiError> { api.accept("") }
        assertFailsWith<ApiError> { collab.invite("pl_1/../x", "kostya") }
        assertFailsWith<ApiError> { collab.leave("", "kostya") }
        assertEquals(0, server.requestCount)
    }
}
