package com.folzy.sonar.features.community

import com.folzy.sonar.core.community.CommunityScope
import com.folzy.sonar.core.community.CommunityStore
import com.folzy.sonar.core.community.GroupChat
import com.folzy.sonar.core.community.GroupId
import com.folzy.sonar.core.community.GroupLock
import com.folzy.sonar.core.dm.DMMessage
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class CommunityLogicTest {
    private val ru = Locale.forLanguageTag("ru")

    private fun chat(last: DMMessage? = null) = GroupChat(GroupId.Public, last, unread = 0, myReadAt = 0, canWrite = true)

    private fun msg(from: String, text: String, deleted: Boolean = false) =
        DMMessage(id = "m", threadId = "g:public", from = from, text = text, sentAt = 1, deleted = deleted)

    private val names = { name: String -> name.replaceFirstChar { it.uppercase() } }

    @Test
    fun `table shows ten rows and fifty after the button`() {
        assertEquals(10, CommunityLogic.limit(false))
        assertEquals(50, CommunityLogic.limit(true))
    }

    @Test
    fun `result of another choice is not shown`() {
        val loaded = CommunityStore.Loaded("week:all:10", null, failed = false)
        assertEquals(loaded, CommunityLogic.shown(loaded, "week:all:10"))
        assertNull(CommunityLogic.shown(loaded, "month:all:10"))
        assertNull(CommunityLogic.shown(null, "week:all:10"))
    }

    @Test
    fun `show more appears only for a full list that was not expanded`() {
        assertTrue(CommunityLogic.canShowMore(10, more = false))
        assertEquals(false, CommunityLogic.canShowMore(9, more = false))
        assertEquals(false, CommunityLogic.canShowMore(10, more = true))
    }

    @Test
    fun `group preview names the author of the last message`() {
        val feed = listOf(msg("ann", "привет"))
        assertEquals("Ann: привет", CommunityLogic.groupPreview(chat(), feed, "me", names))
        assertEquals("Ты: пока", CommunityLogic.groupPreview(chat(), listOf(msg("me", "пока")), "me", names))
    }

    @Test
    fun `group preview falls back to the chat summary, track and empty chat`() {
        assertEquals("Пока пусто", CommunityLogic.groupPreview(chat(), emptyList(), "me", names))
        assertEquals("Bob: привет", CommunityLogic.groupPreview(chat(msg("bob", "привет")), emptyList(), "me", names))
        assertEquals("Ann: Трек", CommunityLogic.groupPreview(chat(), listOf(msg("ann", "")), "me", names))
        // Emoji from real messages belong to the author; only the UI-generated
        // fallback label loses its decorative glyph.
        assertEquals("Ann: 🎵 мой трек", CommunityLogic.groupPreview(chat(), listOf(msg("ann", "🎵 мой трек")), "me", names))
        assertEquals("Сообщение удалено", CommunityLogic.groupPreview(chat(), listOf(msg("ann", "x", deleted = true)), "me", names))
    }

    @Test
    fun `group preview ignores messages of other threads`() {
        val other = DMMessage(id = "x", threadId = "g:deep", from = "ann", text = "привет", sentAt = 2)
        assertEquals("Пока пусто", CommunityLogic.groupPreview(chat(), listOf(other), "me", names))
    }

    @Test
    fun `entry counter sums groups and private threads`() {
        assertEquals(5, CommunityLogic.totalUnread(2, 3))
        assertEquals(0, CommunityLogic.totalUnread(0, 0))
    }

    @Test
    fun `empty table explains itself by scope`() {
        assertTrue("прячут" in CommunityLogic.emptyListeners(CommunityScope.Friends))
        assertEquals("За этот период пусто.", CommunityLogic.emptyListeners(CommunityScope.All))
    }

    @Test
    fun `stub tells offline from signed out`() {
        assertTrue("офлайн" in CommunityLogic.unavailable(true))
        assertTrue("Войди" in CommunityLogic.unavailable(false))
    }

    @Test
    fun `playlist stats are hidden when nobody opened it`() {
        assertNull(CommunityLogic.playlistStats(0, 0))
        assertEquals("открыли 3 · сохранили 1", CommunityLogic.playlistStats(3, 1))
    }

    @Test
    fun `plays take the right plural`() {
        assertEquals("1 прослушивание", CommunityLogic.plays(1))
        assertEquals("3 прослушивания", CommunityLogic.plays(3))
        assertEquals("11 прослушиваний", CommunityLogic.plays(11))
    }

    @Test
    fun `lock text covers forever mute and timed mute`() {
        assertEquals("Ты в муте в чатах", CommunityLogic.lockText(GroupLock.Muted(null), ru, ZoneOffset.UTC))
        val timed = CommunityLogic.lockText(GroupLock.Muted(1_796_999_400_000), ru, ZoneOffset.UTC)
        assertTrue(timed.startsWith("Ты в муте в чатах до "), timed)
        assertTrue("14:30" in timed, timed)
    }

    @Test
    fun `mute wait is the remaining time plus a second, only for a near end`() {
        assertNull(CommunityLogic.muteWaitMs(null, 0))
        assertNull(CommunityLogic.muteWaitMs(1_000, 5_000))
        assertEquals(6_000L, CommunityLogic.muteWaitMs(10_000, 5_000))
        assertNull(CommunityLogic.muteWaitMs(8L * 86_400_000, 0))
    }
}
