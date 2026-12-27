package com.folzy.sonar.features.social

import com.folzy.sonar.core.dm.DMAttachment
import com.folzy.sonar.core.dm.DMCore
import com.folzy.sonar.core.dm.DMMessage
import com.folzy.sonar.core.dm.DMThread
import com.folzy.sonar.core.model.Track
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class SocialLogicTest {
    @Test
    fun retypedEqualTextSurvivesLateAnswer() {
        for (next in listOf("Привет", "Привет ")) {
            val draft = MessageDraft()
            draft.text = "Привет"
            val request = checkNotNull(draft.begin())
            draft.text = ""
            draft.text = next
            draft.finish(request, true)
            assertEquals(next, draft.text)
            check(checkNotNull(draft.begin()).id != request.id)
        }
    }

    @Test
    fun draftLivesAcrossThreadNavigationButNotAfterOwnerChange() {
        val drafts = ConversationDrafts()
        val first = drafts.open("a", 1, "dm:1")
        first.text = "один"
        val pending = checkNotNull(first.begin())
        assertEquals("", drafts.open("a", 1, "group:1").text)
        assertEquals("", drafts.open("a", 1, "dm:2").text)
        val back = drafts.open("a", 1, "dm:1", MessageDraft().apply { text = "старое" })
        assertTrue(back === first)
        assertNull(back.begin())
        first.finish(pending, false)
        val retry = checkNotNull(back.begin())
        assertEquals(pending.id, retry.id)
        back.text = "два"
        first.finish(retry, true)
        assertEquals("два", back.text)
        assertEquals("", drafts.open("b", 2, "dm:1").text)
        assertEquals("", drafts.open("a", 3, "dm:1").text)
    }

    @Test
    fun editingWhileSendingKeepsNewTextAndDoesNotReuseTheOldId() {
        val draft = MessageDraft()
        draft.text = "раз"
        val first = checkNotNull(draft.begin())
        draft.text = "два"
        draft.finish(first, false)
        assertEquals("два", draft.text)
        val second = checkNotNull(draft.begin())
        assertTrue(first.id != second.id)
        draft.text = "три"
        draft.finish(second, true)
        assertEquals("три", draft.text)
        val third = checkNotNull(draft.begin())
        draft.finish(third, false)
        draft.track = Track(ref = "sc:1", title = "T", artist = "A")
        assertTrue(draft.begin()?.id != third.id)
    }

    private val track = Track(ref = "sc:1", title = "Песня", artist = "Артист", coverUrl = "http://c/1.jpg")

    private fun msg(id: String, from: String = "ann", text: String = "привет", at: Long = 1_000, replyTo: String? = null, deleted: Boolean = false) =
        DMMessage(id = id, threadId = "t1", from = from, text = text, replyTo = replyTo, sentAt = at, deleted = deleted)

    @Test
    fun `last line says deleted, track or text`() {
        assertEquals("", SocialLogic.lastLine(null))
        assertEquals("Сообщение удалено", SocialLogic.lastLine(msg("1", deleted = true)))
        assertEquals("Трек", SocialLogic.lastLine(msg("1", text = "")))
        assertEquals("привет", SocialLogic.lastLine(msg("1")))
    }

    @Test
    fun `thread name falls back from display name to nick to room chat`() {
        val peer = DMThread("t", "ann", null, 0, 0)
        assertEquals("Аня", SocialLogic.threadName(peer, mapOf("ann" to "Аня")))
        assertEquals("ann", SocialLogic.threadName(peer, emptyMap()))
        assertEquals("Чат комнаты", SocialLogic.threadName(DMThread("t", null, "r", 0, 0), emptyMap()))
    }

    @Test
    fun `current track is attached only when the clip was pressed`() {
        assertEquals(emptyList(), SocialLogic.attachments(false, track))
        assertEquals(emptyList(), SocialLogic.attachments(true, null))
        assertEquals(listOf<DMAttachment>(DMAttachment.Track("sc:1", "Песня", "Артист", "http://c/1.jpg")), SocialLogic.attachments(true, track))
    }

    @Test
    fun `attachment becomes a playable track without duration`() {
        val back = SocialLogic.trackOf(SocialLogic.attachmentOf(track))
        assertEquals(track.ref, back.ref)
        assertEquals(track.coverUrl, back.coverUrl)
        assertEquals(0, back.durationMs)
    }

    @Test
    fun `draft is trimmed, empty is refused unless a track is attached`() {
        assertEquals("привет", SocialLogic.textToSend("  привет \n", emptyList()))
        assertNull(SocialLogic.textToSend("   ", emptyList()))
        assertEquals("", SocialLogic.textToSend("", SocialLogic.attachments(true, track)))
        assertNull(SocialLogic.textToSend("а".repeat(DMCore.MAX_TEXT + 1), emptyList()))
    }

    @Test
    fun `quote shows the original, skips unknown and marks deleted`() {
        val feed = listOf(msg("1", text = "первое"), msg("2", deleted = true, text = ""), msg("3", replyTo = "1"), msg("4", replyTo = "2"), msg("5", replyTo = "нет"))
        assertEquals("первое", SocialLogic.quoteOf(feed[2], feed))
        assertEquals("Сообщение удалено", SocialLogic.quoteOf(feed[3], feed))
        assertNull(SocialLogic.quoteOf(feed[4], feed))
        assertNull(SocialLogic.quoteOf(feed[0], feed))
    }

    @Test
    fun `delete is offered only for own live messages`() {
        assertTrue(SocialLogic.canDelete(msg("1", from = "me"), "me"))
        assertFalse(SocialLogic.canDelete(msg("2", from = "ann"), "me"))
        assertFalse(SocialLogic.canDelete(msg("3", from = "me", deleted = true), "me"))
    }

    @Test
    fun `mute date is spelled with the year and the time`() {
        val text = SocialLogic.muteDate(1_796_999_400_000, Locale.forLanguageTag("ru"), ZoneOffset.UTC)
        assertTrue("2026" in text, text)
        assertTrue("14:30" in text, text)
        assertTrue("11" in text, text)
    }
}
