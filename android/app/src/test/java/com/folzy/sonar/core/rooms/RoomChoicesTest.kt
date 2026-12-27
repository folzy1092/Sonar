package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.model.SonarJson
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class RoomChoicesTest {
    private val guest = RoomMember("guest", queueEditor = false)
    private val host = RoomMember("host", queueEditor = false)
    private val room = RoomCore.newRoom("r", host, listOf("sc:1", "sc:2", "sc:2", "sc:3"), 10)
        .copy(members = listOf(host, guest), playing = true)

    private fun Room.accept(op: RoomOp, by: String = "guest"): Room =
        checkNotNull(RoomCore.apply(this, by, op, 10).roomOrNull).also { assertEquals(rev + 1, it.rev) }

    private fun Room.reject(op: RoomOp, error: RoomError, by: String = "guest") {
        assertEquals(error, RoomCore.apply(this, by, op, 10).errorOrNull)
    }

    @Test
    fun oldAndPartialSnapshotsHaveNoActionsAndNoExtraPermissions() {
        val legacy = SonarJson.decodeFromString(RoomMember.serializer(), """{"username":"host"}""")
        val mixed = room.copy(members = listOf(legacy, guest.copy(queueEditor = true)))
        assertFalse(RoomCore.supportsChoices(mixed))
        assertFalse(RoomCore.canEditQueue(mixed, "guest"))
        mixed.reject(RoomOp.QueueVote("q1", true), RoomError.Forbidden)
        mixed.reject(RoomOp.QueueReady("q1", false), RoomError.Forbidden)
        mixed.reject(RoomOp.QueueEditorSet("guest", true), RoomError.Forbidden, "host")
        assertTrue(RoomCore.canEditQueue(mixed, "host"))
    }

    @Test
    fun protocolSendsExactEntryAndNullAnswerWithRevision() {
        val member = SonarJson.decodeFromString(RoomMember.serializer(),
            """{"username":"guest","queue_editor":true,"vote_entry":"q2","next_ready":false}""")
        assertEquals(guest.copy(queueEditor = true, voteEntry = "q2", nextReady = false), member)
        fun wire(op: RoomOp, payload: String) {
            val expected = """{"client_rev":7,"op":$payload,"room":"r","type":"room.op"}"""
            assertEquals(expected, RoomWire.opMessage("r", op, 7))
        }
        wire(RoomOp.QueueVote("q2", true), """{"entry_id":"q2","on":true,"type":"queue.vote"}""")
        wire(RoomOp.QueueReady("q2", null), """{"entry_id":"q2","ready":null,"type":"queue.ready"}""")
        wire(RoomOp.QueueReady("q2", false), """{"entry_id":"q2","ready":false,"type":"queue.ready"}""")
        wire(RoomOp.QueueEditorSet("guest", true), """{"on":true,"type":"queue.editor.set","username":"guest"}""")
    }

    @Test
    fun votesAndReadinessFollowOccurrencesNotRefsOrIndices() {
        room.reject(RoomOp.QueueVote("q0", true), RoomError.BadIndex)
        room.reject(RoomOp.QueueReady("q2", true), RoomError.BadIndex)
        val voted = room.accept(RoomOp.QueueVote("q1", true)).accept(RoomOp.QueueVote("q2", true))
        voted.reject(RoomOp.QueueVote("q2", true), RoomError.Noop)
        voted.reject(RoomOp.QueueVote("q1", false), RoomError.Noop)
        val ready = voted.accept(RoomOp.QueueReady("q1", false))
        assertTrue(ready.playing)
        assertEquals(room.anchor, ready.anchor)
        assertEquals(room.queue, ready.queue)
        assertEquals(false, ready.members.last().nextReady)
        val cleared = ready.accept(RoomOp.QueueReady("q1", null)).accept(RoomOp.QueueVote("q2", false))
        assertEquals(guest, cleared.members.last())
        val moved = ready.accept(RoomOp.QueueMove(2, 1), "host")
        assertEquals(guest.copy(voteEntry = "q2"), moved.members.last())
        assertEquals(guest, moved.accept(RoomOp.Next, "host").members.last())
        assertEquals(guest, moved.accept(RoomOp.QueueRemove(1), "host").members.last())
        assertEquals(guest, ready.accept(RoomOp.QueueClear, "host").members.last())
    }

    @Test
    fun editingIsSeparateFromPlaybackAndDoesNotSurviveRevocationOrRejoin() {
        room.reject(RoomOp.QueueEditorSet("guest", true), RoomError.Forbidden)
        room.reject(RoomOp.QueueEditorSet("host", true), RoomError.Forbidden, "host")
        val edited = room.accept(RoomOp.QueueEditorSet("guest", true), "host")
        edited.accept(RoomOp.QueueMove(2, 1))
        edited.accept(RoomOp.QueueRemove(2))
        edited.accept(RoomOp.QueueAdd("sc:9"))
        assertFalse(RoomCore.canControl(edited, "guest"))
        assertFalse(RoomCore.canChangeSpeed(edited, "guest"))
        edited.reject(RoomOp.QueueClear, RoomError.Forbidden)
        edited.reject(RoomOp.Next, RoomError.Forbidden)
        val revoked = edited.accept(RoomOp.QueueEditorSet("guest", false), "host")
        revoked.reject(RoomOp.QueueMove(2, 1), RoomError.Forbidden)
        assertTrue(RoomCore.canEditQueue(revoked.copy(djs = listOf("guest")), "guest"))
        val before = edited.accept(RoomOp.QueueVote("q2", true)).accept(RoomOp.QueueReady("q1", true))
        val returned = before.accept(RoomOp.Leave).accept(RoomOp.Join(before.members.last()))
        assertEquals(listOf(host, guest), returned.members)
        assertEquals(listOf(host, guest), before.accept(RoomOp.Close, "host").members)
    }
}
