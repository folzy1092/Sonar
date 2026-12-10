package com.folzy.sonar.core.dm

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Личные сообщения (`DMCore`) — те же случаи, что iPhone `DMCoreTests` и ПК `dm-core.test.ts`. */
class DMCoreTest {
    private fun msg(id: String, from: String, at: Long, text: String = "привет") =
        DMMessage(id = id, threadId = "t1", from = from, text = text, sentAt = at)

    private val thread = DMThread(id = "t1", peer = "ann", roomId = null, peerReadAt = 200, myReadAt = 150)
    private val room = DMAttachment.Room(roomId = "r", host = "h", title = "t")

    @Test
    fun linkRoundTrip() {
        val link = DMCore.link(SonarLink.Kind.TRACK, "sc:123")
        assertEquals("sonar://track/sc:123", link)
        assertEquals(listOf(SonarLink(SonarLink.Kind.TRACK, "sc:123")), DMCore.parseLinks("лови $link, огонь"))
    }

    @Test
    fun severalKindsNoRepeatsTrailingPunctuation() {
        val text = "sonar://room/r42! и sonar://TRACK/ym:9. ещё раз sonar://track/ym:9 и sonar://album/ymalb:1)"
        assertEquals(
            listOf(
                SonarLink(SonarLink.Kind.ROOM, "r42"),
                SonarLink(SonarLink.Kind.TRACK, "ym:9"),
                SonarLink(SonarLink.Kind.ALBUM, "ymalb:1"),
            ),
            DMCore.parseLinks(text),
        )
    }

    @Test
    fun cyrillicEmojiAndForeignSchemes() {
        assertEquals(listOf(SonarLink(SonarLink.Kind.USER, "фолзи")), DMCore.parseLinks(DMCore.link(SonarLink.Kind.USER, "фолзи")))
        assertEquals(listOf(SonarLink(SonarLink.Kind.USER, "a🎵b")), DMCore.parseLinks(DMCore.link(SonarLink.Kind.USER, "a🎵b")))
        assertEquals(emptyList(), DMCore.parseLinks("https://x.ru/track/1 sonar://play/liked sonar://track/"))
        assertEquals(emptyList(), DMCore.parseLinks("sonar://track/%E0%A4%A"))
        assertEquals(emptyList(), DMCore.parseLinks("sonar://track/%ZZ"))
    }

    @Test
    fun attachmentLinks() {
        assertEquals("sonar://track/sc:1", DMAttachment.Track("sc:1", "a", "b", null).link)
        assertEquals("sonar://playlist/Ab3dE9x", DMAttachment.Playlist("Ab3dE9x", "Вечер", 3, null).link)
        assertEquals("sonar://room/r1", DMAttachment.Room("r1", "h", "x").link)
    }

    @Test
    fun draft() {
        assertEquals(DraftCheck.Failed(DraftError.EMPTY), DMCore.checkDraft("   ", emptyList()))
        assertEquals(DraftCheck.Ok(""), DMCore.checkDraft(" ", listOf(room)))
        val emoji = "🎵".repeat(DMCore.MAX_TEXT)
        assertEquals(DraftCheck.Ok(emoji), DMCore.checkDraft(emoji, emptyList()))
        assertEquals(DraftCheck.Failed(DraftError.TOO_LONG), DMCore.checkDraft("a".repeat(DMCore.MAX_TEXT + 1), emptyList()))
        assertEquals(DraftCheck.Failed(DraftError.TOO_MANY), DMCore.checkDraft("x", List(DMCore.MAX_ATTACHMENTS + 1) { room }))
        assertEquals(DraftCheck.Ok("ку"), DMCore.checkDraft(" \n ку\t", emptyList()))
    }

    @Test
    fun edit() {
        val mine = msg("1", "me", 0)
        assertEquals(mine.copy(text = "ку", editedAt = 10), DMCore.edit(mine, "me", " ку ", 10))
        assertNull(DMCore.edit(mine, "ann", "ку", 10))
        assertNull(DMCore.edit(mine, "me", "привет", 10))
        assertFalse(DMCore.canEdit(mine, "me", DMCore.EDIT_WINDOW_MS + 1))
        assertTrue(DMCore.canEdit(mine, "me", DMCore.EDIT_WINDOW_MS))
        assertNull(DMCore.edit(mine.copy(deleted = true), "me", "ку", 10))
    }

    @Test
    fun retention30Days() {
        val now = DMCore.RETENTION_MS + 1000
        assertEquals(listOf("new"), DMCore.dropExpired(listOf(msg("old", "a", 999), msg("new", "a", 1000)), now).map { it.id })
    }

    @Test
    fun delete() {
        val withRoom = msg("1", "me", 0, "x").copy(attachments = listOf(room))
        val gone = DMCore.delete(withRoom, "me")
        assertEquals("", gone?.text)
        assertEquals(emptyList(), gone?.attachments)
        assertEquals(true, gone?.deleted)
        assertNull(DMCore.delete(msg("1", "ann", 0), "me"))
        assertNull(DMCore.delete(withRoom.copy(deleted = true), "me"))
    }

    @Test
    fun unreadAndSeen() {
        val deleted = msg("4", "ann", 180, "").copy(deleted = true)
        val list = listOf(msg("1", "ann", 100), msg("2", "ann", 160), msg("3", "me", 170), deleted)
        assertEquals(1, DMCore.unreadCount(thread, list, "me"))
        assertTrue(DMCore.seenByPeer(thread, list[2], "me"))
        assertFalse(DMCore.seenByPeer(thread.copy(peerReadAt = 100), list[2], "me"))
        assertFalse(DMCore.seenByPeer(thread, list[1], "me"))
    }

    @Test
    fun unreadTakesTheLargerOfLocalAndServer() {
        val list = listOf(msg("2", "ann", 160))
        assertEquals(1, DMCore.unread(thread, list, "me", emptyMap()))
        assertEquals(5, DMCore.unread(thread, list, "me", mapOf("t1" to 5)))
        assertEquals(0, DMCore.unread(thread, emptyList(), "me", mapOf("t2" to 5)))
    }

    @Test
    fun replyPreview() {
        assertEquals("раз", DMCore.replyPreview(msg("1", "a", 0, "раз\nдва")))
        assertEquals("абв…", DMCore.replyPreview(msg("1", "a", 0, "абвгд"), max = 4))
        assertEquals("абвг", DMCore.replyPreview(msg("1", "a", 0, "абвг"), max = 4))
        assertEquals("🎵🎵🎵…", DMCore.replyPreview(msg("1", "a", 0, "🎵🎵🎵🎵🎵"), max = 4))
        val attached = msg("1", "a", 0, "").copy(attachments = listOf(DMAttachment.Track("sc:1", "Т", "А", null)))
        assertEquals("А — Т", DMCore.replyPreview(attached))
        assertNull(DMCore.replyPreview(msg("1", "a", 0, "x").copy(deleted = true)))
        assertNull(DMCore.replyPreview(null))
    }

    @Test
    fun timelineKeepsLastDuplicateAndSortsByTimeThenId() {
        val other = msg("z", "x", 1).copy(threadId = "t2")
        val list = listOf(msg("b", "me", 20), msg("a", "ann", 10), msg("b", "me", 20, "правка"), other, msg("c", "me", 10))
        val line = DMCore.timeline(list, "t1")
        assertEquals(listOf("a", "c", "b"), line.map { it.id })
        assertEquals("правка", line.last().text)
    }

    @Test
    fun groupRuns() {
        val runs = DMCore.groupRuns(
            listOf(msg("1", "a", 0), msg("2", "a", 1000), msg("3", "b", 2000), msg("4", "b", 2000 + 6 * 60_000)),
        )
        assertEquals(listOf(listOf("1", "2"), listOf("3"), listOf("4")), runs.map { run -> run.map { it.id } })
        assertEquals(emptyList(), DMCore.groupRuns(emptyList()))
    }

    @Test
    fun cleanNick() {
        assertEquals("folzy", DMCore.cleanNick("  @Folzy "))
        assertEquals("a@b", DMCore.cleanNick("A@b"))
    }
}
