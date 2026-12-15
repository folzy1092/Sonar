package com.folzy.sonar.core.community

import com.folzy.sonar.core.dm.DMAttachment
import com.folzy.sonar.core.dm.DMMessage
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Зеркало `CommunityCoreTests` (iPhone, группы) и `groups-core.test.ts` (ПК): правила менять во всех местах.
class GroupsCoreTest {
    private fun msg(id: String, chat: String = "public", from: String = "ann", sentAt: Long = 100, deleted: Boolean = false) =
        DMMessage(id, "g:$chat", from, "t", sentAt = sentAt, deleted = deleted)

    private val author = """"author":{"username":"ann","display_name":"Анна","avatar_url":"https://a/1.png","deep":true}"""

    @Test
    fun threadHelpers() {
        assertEquals("g:deep", GroupsCore.thread(GroupId.Deep))
        assertTrue(GroupsCore.isGroup("g:deep"))
        assertFalse(GroupsCore.isGroup("t_1"))
        assertEquals(GroupId.Deep, GroupsCore.chat("g:deep"))
        assertNull(GroupsCore.chat("g:other"))
        assertNull(GroupsCore.chat("t_1"))
        assertEquals(listOf("Общий", "Deep"), GroupId.entries.map { it.title })
    }

    @Test
    fun messageBecomesDmMessageWithAuthor() {
        val raw = """{"id":"m_1","chat_id":"public","from":"",$author,"text":"привет","reply_to":"m_0","sent_at":1700,"edited_at":1800,"deleted":false,
            "attachments":[{"kind":"track","ref":"sc:1","title":"T","artist":"A","cover_url":""},{"kind":"playlist","id":"p"},{"kind":"track","ref":""}]}"""
        val parsed = assertNotNull(GroupsCore.message(CommunityJson.parse(raw)))
        val m = parsed.message
        assertEquals("g:public", m.threadId)
        assertEquals("ann", m.from) // `from` пуст — берём ник автора
        assertEquals("m_0", m.replyTo)
        assertEquals(1700L, m.sentAt)
        assertEquals(1800L, m.editedAt)
        assertEquals(listOf<Any>(DMAttachment.Track("sc:1", "T", "A", null)), m.attachments)
        assertEquals(ListenerUser("ann", "Анна", "https://a/1.png", true), parsed.author)
    }

    @Test
    fun messageWithoutIdOrChatIsDropped() {
        assertNull(GroupsCore.message(CommunityJson.parse("""{"chat_id":"public"}""")))
        assertNull(GroupsCore.message(CommunityJson.parse("""{"id":"m"}""")))
        assertNull(GroupsCore.message(CommunityJson.parse("[]")))
    }

    @Test
    fun deletedAccountAuthorHasNoUsername() {
        val raw = """{"id":"m_1","chat_id":"public","from":null,"author":{"username":null},"text":"x","sent_at":5,"edited_at":null,"deleted":true}"""
        val parsed = assertNotNull(GroupsCore.message(CommunityJson.parse(raw)))
        assertEquals("", parsed.message.from)
        assertNull(parsed.author)
        assertNull(parsed.message.editedAt)
        assertTrue(parsed.message.deleted)
    }

    @Test
    fun parseGroupsSortsChatsAndSkipsUnknown() {
        val raw = """{"chats":[
            {"id":"deep","last":null,"unread":2,"my_read_at":5,"can_write":true},
            {"id":"secret","unread":1},
            {"id":"public","last":{"id":"m_1","chat_id":"public","from":"ann","text":"hi","sent_at":9},"unread":0,"my_read_at":0,"can_write":true}],
            "muted":true,"muted_until":2000}"""
        val s = assertNotNull(GroupsCore.parse(raw))
        assertEquals(listOf(GroupId.Public, GroupId.Deep), s.chats.map { it.id })
        assertEquals("m_1", s.chats[0].last?.id)
        assertEquals(2, s.chats[1].unread)
        assertEquals(5L, s.chats[1].myReadAt)
        assertTrue(s.chats[1].canWrite)
        assertTrue(s.muted)
        assertEquals(2000L, s.mutedUntil)
        assertNull(GroupsCore.parse("[]"))
    }

    @Test
    fun lastAuthorsComeFromLastMessages() {
        val raw = """{"chats":[{"id":"public","last":{"id":"m_1","chat_id":"public",$author,"sent_at":1}},{"id":"deep","last":null}]}"""
        assertEquals(listOf("ann"), GroupsCore.lastAuthors(raw).map { it.username })
    }

    @Test
    fun threadForTimelineHasNoPeer() {
        val chat = GroupChat(GroupId.Deep, null, 0, 77, true)
        val th = GroupsCore.thread(chat)
        assertEquals("g:deep", th.id)
        assertNull(th.peer)
        assertNull(th.roomId)
        assertEquals(77L, th.myReadAt)
        assertEquals(0L, th.peerReadAt)
    }

    @Test
    fun lockRules() {
        val pub = GroupChat(GroupId.Public, null, 0, 0, true)
        val deep = GroupChat(GroupId.Deep, null, 0, 0, true)
        val free = GroupsState(listOf(pub, deep), muted = false, mutedUntil = null)
        assertNull(GroupsCore.lock(pub, free, 1000))
        assertNull(GroupsCore.lock(deep, free, 1000))
        assertNull(GroupsCore.lock(null, free, 1000))
        val forever = free.copy(muted = true)
        assertEquals(GroupLock.Muted(null), GroupsCore.lock(pub, forever, 1000))
        val until = free.copy(muted = true, mutedUntil = 2000)
        assertEquals(GroupLock.Muted(2000), GroupsCore.lock(pub, until, 1000))
        // мут истёк — можно
        assertNull(GroupsCore.lock(pub, until, 2000))
        assertNull(GroupsCore.lock(deep, until, 3000))
    }

    @Test
    fun removedNewsChatFallsBackToPublicAndIsNotListed() {
        // старый кэш или навигация с убранным чатом: сбрасываем на «Общий», в список не попадает
        assertEquals("g:public", GroupsCore.safeThread("g:news"))
        assertEquals("g:deep", GroupsCore.safeThread("g:deep"))
        assertEquals("t_1", GroupsCore.safeThread("t_1"))
        assertEquals(GroupId.Public, GroupId.safe("news"))
        assertEquals(GroupId.Deep, GroupId.safe("deep"))
        assertNull(GroupId.of("news"))
        val s = assertNotNull(GroupsCore.parse("""{"chats":[{"id":"news","unread":5,"can_write":false},{"id":"public","unread":2,"can_write":true}],"muted":false}"""))
        assertEquals(listOf(GroupId.Public), s.chats.map { it.id })
        assertEquals(2, s.chats.sumOf { it.unread })
    }

    @Test
    fun visibleDropsClosedChats() {
        val chats = listOf(GroupChat(GroupId.Public, null, 0, 0, true))
        val all = listOf(msg("1"), msg("2", chat = "deep"))
        assertEquals(listOf("1"), GroupsCore.visible(all, chats).map { it.id })
    }

    @Test
    fun unreadTakesBiggerOfServerAndLive() {
        val chat = GroupChat(GroupId.Public, null, unread = 1, myReadAt = 50, canWrite = true)
        val live = listOf(
            msg("1", sentAt = 40), // до «прочитано»
            msg("2", sentAt = 60),
            msg("3", sentAt = 70, from = "me"), // своё
            msg("4", sentAt = 80, deleted = true), // удалённое
            msg("5", sentAt = 90),
            msg("6", chat = "deep", sentAt = 95), // чужой чат
        )
        assertEquals(2, GroupsCore.unread(chat, live, "me"))
        assertEquals(5, GroupsCore.unread(chat.copy(unread = 5), live, "me"))
    }

    @Test
    fun readAtIsNotBeforeLatestMessage() {
        val all = listOf(msg("1", sentAt = 500), msg("2", sentAt = 900, chat = "deep"))
        assertEquals(500L, GroupsCore.readAt(all, "g:public", 100))
        assertEquals(1000L, GroupsCore.readAt(all, "g:public", 1000))
        assertEquals(100L, GroupsCore.readAt(emptyList(), "g:public", 100))
    }
}
