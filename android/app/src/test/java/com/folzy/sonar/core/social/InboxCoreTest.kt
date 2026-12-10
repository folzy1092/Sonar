package com.folzy.sonar.core.social

import com.folzy.sonar.core.model.SonarJson
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Реакции и предложения друзей (docs/PACK_2.md §12–§13) — те же случаи, что `InboxCoreTests.swift` и `inbox-core.test.ts`. */
class InboxCoreTest {
    private val now = 1_800_000_000_000L
    private val card = InboxCard("ym:1", "Трек", "Артист", null, 1000)

    private fun item(
        id: String = "i_1",
        kind: String = "suggestion",
        noTrack: Boolean = false,
        emoji: String? = null,
        answer: String? = null,
        created: Long? = null,
        updated: Long? = null,
    ): InboxItem {
        val c = created ?: (now - 1000)
        return InboxItem(id, kind, InboxItem.From("kostya", "Костя"), if (noTrack) null else card, emoji, answer, c, updated ?: c)
    }

    @Test
    fun mergeKeepsFresherVersionNewestFirst() {
        val old = listOf(item("a", answer = "next", updated = now), item("b", created = now - 5000))
        val fresh = listOf(item("a", updated = now - 10), item("c", created = now))
        val out = InboxCore.merge(old, fresh)
        assertEquals(listOf("c", "a", "b"), out.map { it.id })
        assertEquals("next", out.first { it.id == "a" }.answer)
    }

    @Test
    fun mergeTakesNewerVersionAndBreaksTiesById() {
        val old = listOf(item("b", created = 5), item("a", created = 5))
        val out = InboxCore.merge(old, listOf(item("b", answer = "queue", created = 5, updated = 9)))
        assertEquals(listOf("a", "b"), out.map { it.id })
        assertEquals("queue", out.last().answer)
    }

    @Test
    fun cursorIsMaxUpdatedAt() {
        assertEquals(0L, InboxCore.cursor(emptyList()))
        assertEquals(9L, InboxCore.cursor(listOf(item(updated = 5), item(updated = 9))))
    }

    @Test
    fun recentDropsOldAndTrackless() {
        val list = listOf(item("old", created = now - InboxCore.KEEP_MS), item("none", noTrack = true), item("ok"))
        assertEquals(listOf("ok"), InboxCore.recent(list, now).map { it.id })
    }

    @Test
    fun pendingOnlyUnansweredSuggestionsOldestFirst() {
        val list = listOf(
            item("new", created = now - 10),
            item("first", created = now - 100),
            item("done", answer = "queue"),
            item("react", kind = "reaction", emoji = "🔥"),
        )
        assertEquals(listOf("first", "new"), InboxCore.pending(list, now).map { it.id })
    }

    @Test
    fun canReactOncePer30Seconds() {
        assertTrue(InboxCore.canReact(null, now))
        assertFalse(InboxCore.canReact(now - InboxCore.REACT_GAP_MS + 1, now))
        assertTrue(InboxCore.canReact(now - InboxCore.REACT_GAP_MS, now))
    }

    @Test
    fun newReactionsOnlyUnseen() {
        val old = listOf(item("a", kind = "reaction", emoji = "🔥"))
        val fresh = listOf(item("a", kind = "reaction", emoji = "🔥"), item("b", kind = "reaction", emoji = "👀"), item("c"))
        assertEquals(listOf("b"), InboxCore.newReactions(old, fresh).map { it.id })
    }

    @Test
    fun reactionText() {
        assertEquals("Костя 🔥 «Трек»", InboxCore.reactionText(item(kind = "reaction", emoji = "🔥")))
        assertEquals(6, InboxCore.reactions.size)
    }

    @Test
    fun decodesServerItem() {
        val json = """{"id":"i_9","kind":"reaction","from":{"username":"kostya","display_name":""},""" +
            """"track":{"ref":"sc:1","title":"T","artist":"A","cover_url":null,"duration_ms":null},""" +
            """"emoji":"👀","answer":null,"created_at":1,"updated_at":2,"extra":true}"""
        val i = SonarJson.decodeFromString(InboxItem.serializer(), json)
        assertEquals("kostya", i.name)
        assertNull(i.track?.durationMs)
        assertEquals(2L, i.updatedAt)
        assertEquals(0, i.track?.toTrack()?.durationMs)
    }
}
