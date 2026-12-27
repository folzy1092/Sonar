package com.folzy.sonar.core.community

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.dm.DMAttachment
import com.folzy.sonar.core.dm.DMMessage
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/** `GroupsStore` против настоящих ответов сервера (docs/API.md «Групповые чаты»). */
class GroupsStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheFile: File
    private var now = 10_000L
    private var me = "ann"
    private var offline = false
    private var nextId = 0

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
        cacheFile = File(folder.root, GroupsCache.FILE_NAME)
    }

    @After
    fun stop() {
        server.close()
    }

    private fun store(): GroupsStore {
        val vault = SessionVault(InMemorySecretStore())
        vault.save("tok", """{"login":"ann","number":1}""")
        val client = ApiClient(vault, baseUrl = { server.url("/api").toString() }, onSessionEnded = {})
        return GroupsStore(
            client,
            GroupsCache(cacheFile),
            isOffline = { offline },
            hasSession = { true },
            myUsername = { me },
            clock = { now },
            newId = { "m_test${nextId++}" },
        )
    }

    private fun ok(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

    private fun error(code: Int, errorCode: String, message: String) =
        MockResponse.Builder().code(code).body("""{"error":{"code":"$errorCode","message":"$message"}}""").build()

    private fun message(id: String, chat: String = "public", from: String = "kostya", sentAt: Long = 5_000, text: String = "привет", deleted: Boolean = false) =
        """{"id":"$id","chat_id":"$chat","from":"$from","author":{"username":"$from","display_name":"${from.uppercase()}","avatar_url":null,"deep":false},""" +
            """"text":"$text","attachments":[],"reply_to":null,"sent_at":$sentAt,"edited_at":null,"deleted":$deleted}"""

    private fun groups(lastPublic: String = message("m_1"), unread: Int = 2, deep: Boolean = true, muted: Boolean = false, oldNews: Boolean = false): String {
        val deepChat = if (deep) """,{"id":"deep","title":"Deep","last":null,"unread":0,"my_read_at":0,"can_write":true}""" else ""
        // чат «Новости» убран с сервера; в старом кэше он ещё мог остаться
        val news = if (oldNews) """,{"id":"news","title":"Новости","last":null,"unread":7,"my_read_at":0,"can_write":false}""" else ""
        return """{"chats":[{"id":"public","title":"Общий","last":$lastPublic,"unread":$unread,"my_read_at":100,"can_write":true}""" +
            """$deepChat$news],"muted":$muted,"muted_until":null}"""
    }

    private fun event(type: String, message: String): JsonObject =
        CommunityJson.parse("""{"type":"$type","message":$message}""") as JsonObject

    @Test
    fun loadsChatsAuthorsLastMessagesAndWritesCache() = runBlocking<Unit> {
        server.enqueue(ok(groups()))
        val store = store()

        store.load()

        assertEquals(listOf(GroupId.Public, GroupId.Deep), store.chats.map { it.id })
        assertFalse(store.stale.value)
        assertEquals(listOf("m_1"), store.messages.value.map { it.id })
        assertEquals("KOSTYA", store.name("kostya"))
        assertEquals("unknown", store.name("unknown"))
        assertEquals(2, store.unread(GroupId.Public))
        val request = server.takeRequest()
        assertEquals("/api/groups", request.url.encodedPath)
        assertEquals("Bearer tok", request.headers["Authorization"])
        assertTrue(cacheFile.exists())
        assertNotNull(GroupsCache(cacheFile).read("ann"))
    }

    @Test
    fun failureWithoutCacheLeavesEmptyAndNotStale() = runBlocking<Unit> {
        server.enqueue(error(500, "x", "сломалось"))
        val store = store()

        store.load()

        assertNull(store.state.value)
        assertFalse(store.stale.value)
    }

    @Test
    fun failureRaisesCacheOfSameAccountAsStale() = runBlocking<Unit> {
        GroupsCache(cacheFile).write("ann", groups(), 1)
        server.enqueue(error(502, "x", "шлюз"))
        val store = store()

        store.load()

        assertTrue(store.stale.value)
        assertEquals(listOf(GroupId.Public, GroupId.Deep), store.chats.map { it.id })
        assertEquals(listOf("m_1"), store.messages.value.map { it.id })
        // следующий удачный ответ снимает пометку
        server.enqueue(ok(groups(deep = false)))
        store.load()
        assertFalse(store.stale.value)
        assertEquals(listOf(GroupId.Public), store.chats.map { it.id })
    }

    @Test
    fun cacheOfAnotherAccountIsNotShown() = runBlocking<Unit> {
        GroupsCache(cacheFile).write("bob", groups(), 1)
        server.enqueue(error(500, "x", "сломалось"))
        val store = store()

        store.load()

        assertNull(store.state.value)
    }

    @Test
    fun offlineReadsCacheWithoutTouchingNetwork() = runBlocking<Unit> {
        GroupsCache(cacheFile).write("ann", groups(), 1)
        offline = true
        val store = store()

        store.load()

        assertEquals(0, server.requestCount)
        assertTrue(store.stale.value)
        assertEquals(2, store.chats.size)
    }

    @Test
    fun staleStaysWhenListAlreadyShownAndServerFails() = runBlocking<Unit> {
        server.enqueue(ok(groups()))
        server.enqueue(error(500, "x", "сломалось"))
        val store = store()

        store.load()
        store.load()

        assertTrue(store.stale.value)
        assertEquals(2, store.chats.size)
    }

    @Test
    fun vanishedChatTakesItsHistoryWithIt() = runBlocking<Unit> {
        server.enqueue(ok(groups()))
        server.enqueue(ok("""{"messages":[${message("m_d", chat = "deep")}]}"""))
        server.enqueue(ok(groups(deep = false)))
        val store = store()
        store.load()
        store.loadChat(GroupId.Deep)
        assertEquals(setOf("m_1", "m_d"), store.messages.value.map { it.id }.toSet())

        store.load()

        assertEquals(listOf("m_1"), store.messages.value.map { it.id })
        assertFalse(store.hasChat(GroupId.Deep))
        assertTrue(store.hasChat(GroupId.Public))
    }

    @Test
    fun loadChatMergesMessagesByIdAndRemembersAuthors() = runBlocking<Unit> {
        server.enqueue(ok(groups()))
        server.enqueue(ok("""{"messages":[${message("m_1", text = "правка")},${message("m_2", from = "lena", sentAt = 6_000)}]}"""))
        val store = store()
        store.load()

        store.loadChat(GroupId.Public)

        assertEquals(listOf("m_1", "m_2"), store.messages.value.map { it.id })
        assertEquals("правка", store.messages.value[0].text)
        assertEquals("LENA", store.name("lena"))
        server.takeRequest()
        assertEquals("/api/groups/public/messages", server.takeRequest().url.encodedPath)
    }

    @Test
    fun loadChatRefusedRefreshesListInstead() = runBlocking<Unit> {
        server.enqueue(error(403, "deep_required", "Нужна подписка"))
        server.enqueue(ok(groups(deep = false)))
        val store = store()

        store.loadChat(GroupId.Deep)

        assertEquals("/api/groups/deep/messages", server.takeRequest().url.encodedPath)
        assertEquals("/api/groups", server.takeRequest().url.encodedPath)
        assertEquals(1, store.chats.size)
    }

    @Test
    fun pollOpenChatReloadsOnlyWhenChatOpen() = runBlocking<Unit> {
        val store = store()
        store.pollOpenChat()
        assertEquals(0, server.requestCount)

        server.enqueue(ok("""{"messages":[${message("m_9")}]}"""))
        store.setOpenChat(GroupId.Public)
        store.pollOpenChat()

        assertEquals(1, server.requestCount)
        assertEquals(listOf("m_9"), store.messages.value.map { it.id })
    }

    @Test
    fun leavingOldChatDoesNotCloseTheNewOne() {
        val store = store()
        store.setOpenChat(GroupId.Public)
        store.setOpenChat(GroupId.Deep)
        store.clearOpenChat(GroupId.Public)
        assertEquals(GroupId.Deep, store.openChat.value)
        store.clearOpenChat(GroupId.Deep)
        assertEquals(null, store.openChat.value)
    }

    @Test
    fun receiveAddsEditsAndDeletesButNotFromNowhere() {
        val store = store()

        store.receive(event("group.message", message("m_1", text = "раз")))
        assertEquals(listOf("раз"), store.messages.value.map { it.text })
        assertEquals("KOSTYA", store.name("kostya"))

        store.receive(event("group.edit", message("m_1", text = "два")))
        assertEquals(listOf("два"), store.messages.value.map { it.text })

        store.receive(event("group.delete", message("m_1", text = "", deleted = true)))
        assertTrue(store.messages.value.single().deleted)

        // правка и удаление неизвестного — мимо
        store.receive(event("group.edit", message("m_x")))
        store.receive(event("group.delete", message("m_y", deleted = true)))
        // не группа и мусор — мимо
        store.receive(event("dm.message", message("m_z")))
        store.receive(CommunityJson.parse("""{"type":"group.message","message":{"text":"без id"}}""") as JsonObject)
        assertEquals(1, store.messages.value.size)
    }

    @Test
    fun liveMessagesCountAsUnreadUntilRead() = runBlocking<Unit> {
        server.enqueue(ok(groups(lastPublic = "null", unread = 0)))
        val store = store()
        store.load()
        assertEquals(0, store.unread(GroupId.Public))

        store.receive(event("group.message", message("m_1", sentAt = 500)))
        store.receive(event("group.message", message("m_2", from = "ann", sentAt = 600))) // своё
        assertEquals(1, store.unread(GroupId.Public))

        server.enqueue(ok("""{"at":20000}"""))
        store.read(GroupId.Public)

        assertEquals(0, store.unread(GroupId.Public))
        val request = server.takeRequest().let { server.takeRequest() }
        assertEquals("POST", request.method)
        assertEquals("/api/groups/public/read", request.url.encodedPath)
        // «прочитано» не раньше последнего сообщения ленты и не раньше часов
        assertTrue(request.body!!.utf8().contains("\"at\":10000"), request.body!!.utf8())
        assertEquals(20000L, store.chats.first { it.id == GroupId.Public }.myReadAt)
    }

    @Test
    fun sendPutsDraftThenServerMessageAndPostsTracksOnly() = runBlocking<Unit> {
        server.enqueue(ok(message("m_test0", from = "ann", sentAt = 10_001, text = "жив"), code = 201))
        val store = store()
        val track = DMAttachment.Track("sc:1", "Трек", "Артист", null)
        val playlist = DMAttachment.Playlist("p", "Список", 3, null)

        val sent = store.send(GroupId.Public, "жив", listOf(track, playlist))

        assertTrue(sent)
        assertEquals(listOf("m_test0"), store.messages.value.map { it.id })
        assertEquals(10_001L, store.messages.value.single().sentAt)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/groups/public/messages", request.url.encodedPath)
        val body = request.body!!.utf8()
        assertEquals(
            """{"id":"m_test0","text":"жив","attachments":[{"kind":"track","ref":"sc:1","title":"Трек","artist":"Артист"}]}""",
            body,
        )
    }

    @Test
    fun sendDraftIsVisibleWhileRequestIsInFlightAndGoneOnError() = runBlocking<Unit> {
        server.enqueue(error(429, "too_fast", "Слишком часто"))
        server.enqueue(ok(groups(muted = true)))
        val store = store()

        val sent = store.send(GroupId.Public, "спам", emptyList())

        assertFalse(sent)
        assertTrue(store.messages.value.none { it.text == "спам" })
        assertEquals("Слишком часто", store.lastError.value)
        // после отказа список перечитан: мут мог смениться
        server.takeRequest()
        assertEquals("/api/groups", server.takeRequest().url.encodedPath)
        assertEquals(GroupLock.Muted(null), store.lock(GroupId.Public))
        store.clearError()
        assertNull(store.lastError.value)
    }

    @Test
    fun sendDoesNothingOffline() = runBlocking<Unit> {
        offline = true
        val store = store()

        assertFalse(store.send(GroupId.Public, "текст", emptyList()))

        assertEquals(0, server.requestCount)
        assertTrue(store.messages.value.isEmpty())
    }

    @Test
    fun deleteReplacesMessageWithServerVersion() = runBlocking<Unit> {
        server.enqueue(ok(message("m_1", from = "ann", text = "", deleted = true)))
        val store = store()
        store.receive(event("group.message", message("m_1", from = "ann")))
        val own: DMMessage = store.messages.value.single()

        store.delete(own)

        assertTrue(store.messages.value.single().deleted)
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/groups/public/messages/m_1", request.url.encodedPath)
    }

    @Test
    fun deleteRefusedShowsServerText() = runBlocking<Unit> {
        server.enqueue(error(403, "not_allowed", "Нельзя удалить чужое"))
        val store = store()
        store.receive(event("group.message", message("m_1")))

        store.delete(store.messages.value.single())

        assertEquals("Нельзя удалить чужое", store.lastError.value)
        assertFalse(store.messages.value.single().deleted)
    }

    @Test
    fun deleteOfDmThreadMessageIsIgnored() = runBlocking<Unit> {
        store().delete(DMMessage("m_1", "t_dm", "ann", "x", sentAt = 1))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun lockFollowsMute() = runBlocking<Unit> {
        server.enqueue(ok(groups()))
        server.enqueue(ok(groups(muted = true)))
        val store = store()
        assertNull(store.lock(GroupId.Public))

        store.load()

        assertNull(store.lock(GroupId.Public))
        assertNull(store.lock(GroupId.Deep))
        store.load()
        assertEquals(GroupLock.Muted(null), store.lock(GroupId.Public))
    }

    @Test
    fun oldNewsChatFromCacheIsNotListedNorCounted() = runBlocking<Unit> {
        GroupsCache(cacheFile).write("ann", groups(oldNews = true), 1)
        server.enqueue(error(502, "x", "шлюз"))
        val store = store()

        store.load()

        assertEquals(listOf(GroupId.Public, GroupId.Deep), store.chats.map { it.id })
        assertEquals(2, store.chats.sumOf { store.unread(it.id) })
    }

    @Test
    fun resetClearsEverythingIncludingCacheFile() = runBlocking<Unit> {
        server.enqueue(ok(groups()))
        val store = store()
        store.load()
        store.setOpenChat(GroupId.Public)
        assertTrue(cacheFile.exists())

        store.reset()

        assertNull(store.state.value)
        assertTrue(store.messages.value.isEmpty())
        assertTrue(store.authors.value.isEmpty())
        assertNull(store.openChat.value)
        assertFalse(store.stale.value)
        assertFalse(cacheFile.exists())
    }

    @Test
    fun otherAccountStartsWithCleanSlate() = runBlocking<Unit> {
        server.enqueue(ok(groups()))
        server.enqueue(error(500, "x", "сломалось"))
        val store = store()
        store.load()

        me = "bob"
        store.receive(event("group.message", message("m_new")))

        // у ann в кэше её чаты, у bob — ничего: при сбое сервера чужое не поднимается
        assertEquals(listOf("m_new"), store.messages.value.map { it.id })
        store.load()
        assertNull(store.state.value)
    }

    @Test
    fun deletedAuthorNameIsPlaceholder() {
        assertEquals("Удалённый аккаунт", store().name(""))
    }

    @Test
    fun lateSendCannotRepopulateAClosedProfile() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(201).body(message("m_delayed")).bodyDelay(300, TimeUnit.MILLISECONDS).build())
        val store = store()
        val pending = async(Dispatchers.IO) { store.send(GroupId.Public, "первый", emptyList(), id = "m_delayed") }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        store.reset()
        assertFalse(pending.await())
        assertTrue(store.messages.value.isEmpty())
        assertNull(store.lastError.value)
    }

    @Test
    fun exitDuringLoadDoesNotWriteCacheNorFillState() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(200).body(groups()).bodyDelay(300, TimeUnit.MILLISECONDS).build())
        val store = store()
        val pending = async(Dispatchers.IO) { store.load() }
        while (server.requestCount == 0) Thread.sleep(5)
        // выход, пока ответ ещё идёт
        store.reset()
        pending.await()
        assertNull(store.state.value)
        assertEquals(emptyList(), store.messages.value)
        assertFalse(cacheFile.exists())
    }

    @Test
    fun newerLoadWinsOverOlderOneThatFinishesLater() = runBlocking<Unit> {
        server.enqueue(MockResponse.Builder().code(200).body(groups(unread = 7)).bodyDelay(300, TimeUnit.MILLISECONDS).build())
        server.enqueue(ok(groups(unread = 1)))
        val store = store()
        val slow = async(Dispatchers.IO) { store.load() }
        while (server.requestCount == 0) Thread.sleep(5)
        store.load()
        slow.await()
        assertEquals(1, store.chats.first { it.id == GroupId.Public }.unread)
    }
}
