package com.folzy.sonar.core.dm

import com.folzy.sonar.core.model.SonarJson
import kotlin.random.Random
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString

/** Разбор ответов и событий сервера, слияние сообщений, непрочитанные — как iPhone `DMLiveTests` и ПК `dm-live.test.ts`. */
class DMWireTest {
    private fun wireMessage(
        id: String = "m_abcdef",
        thread: String = "t_1",
        from: String = "mira",
        at: Long = 5,
        text: String = "лови",
    ) = """{"id":"$id","thread_id":"$thread","from":"$from","text":"$text","attachments":[],"reply_to":null,"sent_at":$at,"edited_at":null,"deleted":false}"""

    private fun msg(id: String, from: String, at: Long, thread: String = "t_1", text: String = "привет") =
        DMMessage(id = id, threadId = thread, from = from, text = text, sentAt = at)

    private fun state(vararg threads: DMThread, messages: List<DMMessage> = emptyList(), unread: Map<String, Int> = emptyMap()) =
        DMState(me = "me", threads = threads.toList(), messages = messages, serverUnread = unread)

    private val thread = DMThread("t_1", "mira", null, peerReadAt = 0, myReadAt = 0)

    // --- формы сервера

    @Test
    fun decodesServerMessageAndDropsUnknownAttachments() {
        val json = """{"id":"m_abcdef","thread_id":"t_1","from":"mira","text":"лови","attachments":[{"kind":"track","ref":"sc:1","title":"zombie","artist":"A","cover_url":null},{"kind":"junk"}],"reply_to":null,"sent_at":1790000000000,"edited_at":null,"deleted":false}"""
        val m = SonarJson.decodeFromString(DMWireMessage.serializer(), json).toModel()
        assertEquals("t_1", m.threadId)
        assertEquals(1_790_000_000_000L, m.sentAt)
        assertEquals(listOf<DMAttachment>(DMAttachment.Track("sc:1", "zombie", "A", null)), m.attachments)
    }

    @Test
    fun messageWithoutAuthorGetsEmptyFrom() {
        val json = """{"id":"m_1","thread_id":"t","text":"x","attachments":[],"sent_at":1,"deleted":false}"""
        assertEquals("", SonarJson.decodeFromString(DMWireMessage.serializer(), json).toModel().from)
    }

    @Test
    fun attachmentRoundTrip() {
        val room = DMAttachment.Room("r1", "mira", "Вечер")
        assertEquals(room, DMWire.attachment(DMWire.wire(room)))
        val playlist = DMAttachment.Playlist("pl_1", "Микс", 3, null)
        assertEquals(playlist, DMWire.attachment(DMWire.wire(playlist)))
        val track = DMAttachment.Track("sc:1", "T", "A", "https://c/1.jpg")
        assertEquals(track, DMWire.attachment(DMWire.wire(track)))
    }

    @Test
    fun incompleteAttachmentsAreDropped() {
        assertEquals(null, DMWire.attachment(DMWireMessage.Attachment(kind = "track", ref = "sc:1")))
        assertEquals(null, DMWire.attachment(DMWireMessage.Attachment(kind = "playlist", title = "x")))
        assertEquals(null, DMWire.attachment(DMWireMessage.Attachment(kind = "room")))
    }

    @Test
    fun sendBodyUsesServerFieldNamesAndOmitsNulls() {
        val body = DMSendBody("m_1", "привет", listOf(DMWire.wire(DMAttachment.Track("sc:1", "T", "A", null))), null)
        val json = SonarJson.encodeToString(body)
        assertTrue("\"reply_to\"" !in json && "\"cover_url\"" !in json, json)
        assertTrue("\"kind\":\"track\"" in json && "\"ref\":\"sc:1\"" in json, json)
    }

    @Test
    fun clientIdMatchesServerFormat() {
        val id = DMWire.clientId(Random(1))
        assertTrue(Regex("m_[A-Za-z0-9_-]{6,40}").matches(id), id)
        assertEquals(22, id.length)
    }

    @Test
    fun upsertReplacesByIdOrAppends() {
        val a = msg("m_1", "me", 1, text = "раз")
        assertEquals(listOf("правка"), DMWire.upsert(listOf(a), a.copy(text = "правка")).map { it.text })
        assertEquals(listOf("m_1", "m_2"), DMWire.upsert(listOf(a), msg("m_2", "me", 2)).map { it.id })
    }

    @Test
    fun pathIdKeepsOnlyIdCharacters() {
        assertEquals("m_ab-12", DMWire.pathId("m_ab-12"))
        assertEquals("abc", DMWire.pathId("a/b?c"))
    }

    // --- события сокета

    @Test
    fun parsesDmMessageEvents() {
        for (type in listOf("dm.message", "dm.edit", "dm.delete")) {
            val event = LiveEvent.parse("""{"type":"$type","message":${wireMessage()}}""")
            assertIs<LiveEvent.Message>(event)
            assertEquals(type, event.type)
            assertEquals("t_1", event.message.threadId)
        }
    }

    @Test
    fun parsesReadEvent() {
        val event = LiveEvent.parse("""{"type":"dm.read","thread_id":"t_1","user":"mira","at":1790000000123}""")
        assertEquals(LiveEvent.Read("t_1", "mira", 1_790_000_000_123L), event)
    }

    @Test
    fun groupEventsAreRoutedBeforeDmEvenWithoutThreadId() {
        val event = LiveEvent.parse("""{"type":"group.message","message":{"id":"g1","chat_id":"public","text":"hi"}}""")
        assertIs<LiveEvent.Group>(event)
        assertEquals("public", (event.raw["message"] as kotlinx.serialization.json.JsonObject)["chat_id"]?.toString()?.trim('"'))
    }

    @Test
    fun inboxItemCarriesItsObject() {
        val event = LiveEvent.parse("""{"type":"inbox.item","item":{"id":"i1","kind":"reaction"}}""")
        assertIs<LiveEvent.Inbox>(event)
        assertEquals("i1", event.item["id"]?.toString()?.trim('"'))
        assertEquals(LiveEvent.Ignored, LiveEvent.parse("""{"type":"inbox.item"}"""))
    }

    @Test
    fun helloAndUnknownTypesAreOther() {
        assertIs<LiveEvent.Other>(LiveEvent.parse("""{"type":"hello","server_ts":1}"""))
        assertEquals("friend.request", (LiveEvent.parse("""{"type":"friend.request","from":"a"}""") as LiveEvent.Other).type)
    }

    @Test
    fun garbageIsIgnored() {
        assertEquals(LiveEvent.Ignored, LiveEvent.parse("не json"))
        assertEquals(LiveEvent.Ignored, LiveEvent.parse("[1,2]"))
        assertEquals(LiveEvent.Ignored, LiveEvent.parse("""{"no":"type"}"""))
        assertEquals(LiveEvent.Ignored, LiveEvent.parse("""{"type":"dm.message"}"""))
        assertEquals(LiveEvent.Ignored, LiveEvent.parse("""{"type":"dm.message","message":{"id":"x"}}"""))
        assertEquals(LiveEvent.Ignored, LiveEvent.parse("""{"type":"dm.read","thread_id":"t"}"""))
    }

    // --- состояние

    @Test
    fun incomingMessageInClosedThreadCountsAsUnread() {
        val event = LiveEvent.parse("""{"type":"dm.message","message":${wireMessage()}}""")
        val reduced = DMReducer.applyLive(state(thread), event, openThread = null)
        assertEquals(1, reduced.state.serverUnread["t_1"])
        assertEquals(1, reduced.state.totalUnread)
        assertEquals(false, reduced.reloadThreads)
        assertEquals(1, reduced.state.messages.size)
    }

    @Test
    fun incomingMessageInOpenThreadOrFromMeIsNotCounted() {
        val event = LiveEvent.parse("""{"type":"dm.message","message":${wireMessage()}}""")
        assertEquals(emptyMap(), DMReducer.applyLive(state(thread), event, openThread = "t_1").state.serverUnread)
        val mine = LiveEvent.parse("""{"type":"dm.message","message":${wireMessage(from = "me")}}""")
        assertEquals(emptyMap(), DMReducer.applyLive(state(thread), mine, openThread = null).state.serverUnread)
    }

    @Test
    fun editAndDeleteReplaceWithoutCounting() {
        val first = DMReducer.applyLive(state(thread), LiveEvent.parse("""{"type":"dm.message","message":${wireMessage()}}"""), null).state
        val edited = DMReducer.applyLive(first, LiveEvent.parse("""{"type":"dm.edit","message":${wireMessage(text = "правка")}}"""), null).state
        assertEquals(listOf("правка"), edited.messages.map { it.text })
        assertEquals(1, edited.serverUnread["t_1"])
    }

    @Test
    fun messageInUnknownThreadAsksToReloadThreads() {
        val event = LiveEvent.parse("""{"type":"dm.message","message":${wireMessage(thread = "t_new")}}""")
        val reduced = DMReducer.applyLive(state(thread), event, openThread = null)
        assertTrue(reduced.reloadThreads)
        assertEquals(1, reduced.state.serverUnread["t_new"])
    }

    @Test
    fun peerReadMovesCursorForwardOnly() {
        val read = { at: Long -> LiveEvent.Read("t_1", "mira", at) }
        val s1 = DMReducer.applyLive(state(thread), read(100), null).state
        assertEquals(100, s1.threads.single().peerReadAt)
        assertEquals(100, DMReducer.applyLive(s1, read(50), null).state.threads.single().peerReadAt)
        assertEquals(0, DMReducer.applyLive(state(thread), LiveEvent.Read("t_1", "me", 100), null).state.threads.single().peerReadAt)
    }

    @Test
    fun threadsLoadedMergesLastMessagesNamesAndUnread() {
        val wire = SonarJson.decodeFromString(
            DMThreadsBody.serializer(),
            """{"threads":[{"id":"t_1","room_id":null,"peer":{"username":"mira","display_name":"Мира"},"last":${wireMessage(at = 20)},"unread":2,"my_read_at":10,"peer_read_at":15},
              {"id":"t_2","peer":{"username":"ann","display_name":""},"last":null,"unread":null,"my_read_at":0,"peer_read_at":0}]}""",
        )
        val old = DMState(me = "me", messages = listOf(msg("m_old", "mira", 1, text = "старое")), names = mapOf("zed" to "Зед"))
        val next = DMReducer.threadsLoaded(old, wire.threads)
        assertEquals(listOf("t_1", "t_2"), next.threads.map { it.id })
        assertEquals(DMThread("t_1", "mira", null, peerReadAt = 15, myReadAt = 10), next.threads[0])
        assertEquals(mapOf("zed" to "Зед", "mira" to "Мира", "ann" to "ann"), next.names)
        assertEquals(mapOf("t_1" to 2, "t_2" to 0), next.serverUnread)
        assertEquals(listOf("m_old", "m_abcdef"), next.messages.map { it.id })
        assertEquals("ann", next.nameOf("ann"))
        assertEquals("nobody", next.nameOf("nobody"))
    }

    @Test
    fun pageLoadedMergesByIdInTimelineOrder() {
        val page = listOf(
            SonarJson.decodeFromString(DMWireMessage.serializer(), wireMessage(id = "m_b", at = 20)),
            SonarJson.decodeFromString(DMWireMessage.serializer(), wireMessage(id = "m_a", at = 10)),
        )
        val before = state(thread, messages = listOf(msg("m_b", "mira", 20, text = "старая версия")))
        val after = DMReducer.pageLoaded(before, page)
        assertEquals(listOf("m_a", "m_b"), after.timeline("t_1").map { it.id })
        assertEquals("лови", after.timeline("t_1").last().text)
    }

    @Test
    fun markReadMovesMyCursorAndClearsServerCount() {
        val before = state(thread, unread = mapOf("t_1" to 3, "t_2" to 1))
        val after = DMReducer.markRead(before, "t_1", 500)
        assertEquals(500, after.threads.single().myReadAt)
        assertEquals(mapOf("t_1" to 0, "t_2" to 1), after.serverUnread)
        assertEquals(0, after.unread(after.threads.single()))
    }
}
