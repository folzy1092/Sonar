package com.folzy.sonar.playback

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackBookmarksTest {
    @get:Rule val temp = TemporaryFolder()
    private val rec = Recording("sc:studio9", 90_000L)
    private val work = bookmarkWork(" Lagoon　 North ", "STUDIO")
    private fun open(server: String? = "local", user: String? = "one") = TrackBookmarks(temp.root, server, user)
    private fun add() = open().add(emptyList(), rec, work, 42_157L, "   Drop\n2 ") { true }

    @Test fun versionsRequireConfirmationAndKeepOriginalBinding() {
        val saved = add()
        val mark = open().read().single()
        val other = Recording("ym:clip", 86_000L)
        assertEquals("Drop 2", mark.label)
        assertEquals(42_157L, mark.at)
        assertEquals(work, bookmarkWork("lagoon north", "Ｓtudio"))
        assertEquals(BookmarkAction.Seek, mark.action(rec, ""))
        assertEquals(BookmarkAction.Ask, mark.action(rec.copy(duration = 89_999), ""))
        assertEquals(BookmarkAction.Ask, mark.action(other.copy(duration = rec.duration), work))
        assertEquals(BookmarkAction.Ask, mark.action(other, work))
        assertEquals(BookmarkAction.Hidden, mark.action(other, bookmarkWork("lagoon", "Studio")))
        assertEquals(BookmarkAction.Outside, mark.action(other.copy(duration = mark.at), work))
        assertFails { open().bind(saved, mark, other, "") { true } }
        assertFails { open().bind(saved, mark, other.copy(duration = mark.at), work) { true } }
        val bound = open().bind(saved, mark, other, work) { true }
        assertEquals(BookmarkAction.Seek, open().read().single().action(rec, ""))
        assertEquals(BookmarkAction.Seek, open().read().single().action(other, ""))
        assertEquals(BookmarkAction.Ask, open().read().single().action(other.copy(duration = 100_000), ""))
        assertFails { open().remove(saved, mark) { true } }
        open().remove(bound, bound.single()) { true }
        assertTrue(open().read().isEmpty())
    }

    @Test fun userServerAndGenerationIsolated() {
        val saved = add()
        assertTrue(open(user = "other").read().isEmpty())
        assertTrue(open(user = null).read().isEmpty())
        assertTrue(open(server = "another").read().isEmpty())
        val contents = temp.root.walk().single { it.isFile }.readText()
        assertFalse("lagoon" in contents)
        assertFalse("one" in contents)
        var count = 0
        assertFails { open().remove(saved, saved.single()) { ++count == 1 } }
        assertEquals(saved, open().read())
    }

    @Test fun corruptDocumentIsNeverSilentlyOverwritten() {
        add()
        val file = temp.root.walk().single { it.isFile }
        file.writeText("bad")
        assertFails { add() }
        assertEquals("bad", file.readText())
    }

    @Test fun limitsAndInvalidRefs() {
        assertFails { open().add(emptyList(), rec, work, -1, "") { true } }
        assertFails { open().add(emptyList(), rec, work, rec.duration, "") { true } }
        assertFails { open().add(emptyList(), Recording("file:///bad", 123), "", 0, "") { true } }
        assertEquals("", bookmarkWork("", "artist"))
        val symbols = "\uD834\uDD1E".repeat(80)
        assertEquals(symbols, bookmarkLabel(symbols + "tail"))
        assertEquals("", open().add(emptyList(), rec, work, 0, "") { true }.single().label)
    }
}
