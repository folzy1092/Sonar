package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.model.SonarJson
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.decodeFromString
import org.junit.Test

/** Комнаты (`RoomCore`) — те же случаи, что iPhone `RoomCoreTests` и ПК `room-core.test.ts`. (`RoomSync` — в своём тесте.) */
class RoomCoreTest {
    private fun m(username: String) = RoomMember(username)

    private fun ok(result: RoomResult): Room = when (result) {
        is RoomResult.Ok -> result.room
        is RoomResult.Failure -> fail("ошибка ${result.error}")
    }

    private fun err(room: Room, by: String, op: RoomOp, now: Long = 2000): RoomError? =
        RoomCore.apply(room, by, op, now).errorOrNull

    @Test
    fun sharedBlendUsesServerClockAndLocalHold() {
        val gains = (0..32).joinToString(",") { i ->
            val angle = i * kotlin.math.PI / 64
            val x = kotlin.math.round(kotlin.math.cos(angle) * 1e7) / 1e7
            val y = kotlin.math.round(kotlin.math.sin(angle) * 1e7) / 1e7
            "[$x,$y]"
        }
        val plan = SonarJson.decodeFromString<RoomBlend>("""{
            "id":"b9","version":1,"a":"r2","b":"r3","stage":"armed",
            "a_end_ms":30000,"a_out_ms":24000,"b_in_ms":1100,"b_end_ms":30000,
            "duration_ms":6000,"start_ms":25000,"gains":[$gains],"rates":[1,1],"ready":["host"]
        }""")
        val r = room().copy(playing = true, speed = 1.0, anchor = RoomAnchor(1000, 0), blend = plan,
            queue = listOf(RoomItem("sc:1", "host", "r2"), RoomItem("sc:1", "host", "r3")))
        val mix = assertNotNull(plan.frame(r, 28000, 30000, 30000, false))
        assertTrue(mix.runB)
        assertEquals(27000L, mix.aMs)
        assertEquals(4100L, mix.bMs)
        assertEquals(0.7071068, mix.aGain, 1e-7)
        assertEquals(mix.bGain, mix.aGain)
        assertEquals(false, plan.frame(r, 28000, 30000, 30000, true)?.runB)
        assertEquals(false, plan.frame(r, 24999, 30000, 30000, false)?.runB)
        assertEquals(7200L, plan.frame(r, 31100, 30000, 30000, false)?.bMs)
        assertEquals(true, plan.frame(r, 31100, 30000, 30000, false)?.finished)
        assertFalse(plan.matches(r, 30000, 31000))
        val paused = r.copy(playing = false, anchor = RoomAnchor(28000, 27000), blend = plan.copy(start = null))
        assertEquals(4100L, paused.blend?.frame(paused, 58000, 30000, 30000, false)?.bMs)
        assertFalse(plan.matches(r.copy(queue = r.queue.reversed()), 30000, 30000))
    }

    private fun room(): Room {
        var r = RoomCore.newRoom("r1", m("host"), listOf("sc:1", "ym:2", "sc:3"), 1000)
        for (u in listOf("dj", "ann")) r = ok(RoomCore.apply(r, u, RoomOp.Join(m(u)), 1000))
        return ok(RoomCore.apply(r, "host", RoomOp.DjSet("dj", true), 1000))
    }

    @Test
    fun roles() {
        val r = room()
        assertEquals(listOf(RoomRole.Host, RoomRole.Leader), RoomCore.roles(r, "host"))
        assertEquals(RoomRole.Dj, RoomCore.mainRole(r, "dj"))
        assertEquals(RoomRole.Listener, RoomCore.mainRole(r, "ann"))
        assertEquals(emptyList(), RoomCore.roles(r, "stranger"))
    }

    @Test
    fun rights() {
        val r = room()
        assertTrue(RoomCore.can(r, "host", RoomOp.Play()))
        assertFalse(RoomCore.can(r, "dj", RoomOp.Play()))
        assertTrue(RoomCore.can(r, "dj", RoomOp.QueueAdd("a")))
        assertFalse(RoomCore.can(r, "ann", RoomOp.QueueAdd("a")))
        assertTrue(RoomCore.can(r, "ann", RoomOp.Suggest("a")))
        assertFalse(RoomCore.can(r, "dj", RoomOp.Close))
        assertFalse(RoomCore.can(r, "stranger", RoomOp.Suggest("a")))
    }

    @Test
    fun opensPausedAndRevGrowsOnlyOnAccepted() {
        val r = room()
        assertFalse(r.playing)
        assertEquals(RoomError.Forbidden, err(r, "ann", RoomOp.Play()))
        val played = ok(RoomCore.apply(r, "host", RoomOp.Play(), 2000))
        assertEquals(r.rev + 1, played.rev)
        assertEquals(RoomError.Noop, err(played, "host", RoomOp.Play()))
    }

    @Test
    fun passLeaderKeepsPosition() {
        val r = ok(RoomCore.apply(room(), "host", RoomOp.Play(10_000), 2000))
        val passed = ok(RoomCore.apply(r, "host", RoomOp.LeaderSet("ann"), 5000))
        assertEquals("ann", passed.leader)
        assertEquals(13_000L, RoomCore.anchorPosition(passed, 5000))
        assertFalse(RoomCore.can(passed, "ann", RoomOp.Pause(0)))
        assertTrue(RoomCore.can(passed, "host", RoomOp.Pause(0)))
        assertTrue(RoomCore.can(passed, "host", RoomOp.LeaderSet("dj")))
        assertEquals(RoomError.NoUser, err(passed, "host", RoomOp.LeaderSet("nope")))
    }

    @Test
    fun delegatedLeaderHasNavigationButNoGlobalPauseSpeedOrRoleGrant() {
        val r = room().copy(leader = "ann")
        for (user in listOf("host", "ann")) {
            for (operation in listOf(RoomOp.Next, RoomOp.Prev, RoomOp.Jump(1), RoomOp.Seek(250))) {
                assertFalse(ok(RoomCore.apply(r, user, operation, 2000)).playing)
            }
        }
        for (user in listOf("ann", "dj")) {
            assertEquals(RoomError.Forbidden, err(r, user, RoomOp.Play()))
            assertEquals(RoomError.Forbidden, err(r, user, RoomOp.Pause(500)))
            assertEquals(RoomError.Forbidden, err(r, user, RoomOp.DjSet(user, true)))
            assertEquals(RoomError.Forbidden, err(r, user, RoomOp.LeaderSet("dj")))
        }
        assertEquals(RoomError.Forbidden, err(r, "ann", RoomOp.SpeedSet(1.25)))
        assertTrue(RoomCore.canChangeSpeed(r, "dj"))
        val revoked = ok(RoomCore.apply(r, "host", RoomOp.DjSet("dj", false), 0))
        assertEquals(RoomError.Forbidden, err(revoked, "dj", RoomOp.SpeedSet(1.25)))
    }

    @Test
    fun sharedSpeedReanchorsWithHundredthsAndPreservesWarmupAndPause() {
        val warm = room().copy(playing = true, anchor = RoomAnchor(2000, 0))
        val fast = ok(RoomCore.apply(warm, "dj", RoomOp.SpeedSet(1.25), 1500))
        assertEquals(warm.anchor, fast.anchor)
        assertEquals(2L, RoomCore.anchorPosition(fast.copy(speed = 1.5), 2001))
        assertEquals(12_500L, RoomCore.anchorPosition(fast, 12_000))
        assertEquals(8501L, RoomCore.advanceWait(fast, 1500, 10_001))
        assertEquals(RoomError.Noop, err(fast, "host", RoomOp.Play(77)))
        val slower = ok(RoomCore.apply(fast, "host", RoomOp.SpeedSet(0.9), 12_000))
        assertEquals(RoomAnchor(12_000, 12_500), slower.anchor)
        val paused = ok(RoomCore.apply(slower, "host", RoomOp.Pause(99), 13_000))
        assertEquals(RoomAnchor(13_000, 13_400), paused.anchor)
        val changed = ok(RoomCore.apply(paused, "dj", RoomOp.SpeedSet(2.0), 17_000))
        assertEquals(13_400L, RoomCore.anchorPosition(changed, 28_000))
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.49, 1.235, 2.01)) {
            assertEquals(RoomError.BadSpeed, err(fast, "host", RoomOp.SpeedSet(value)))
        }
        for (i in 50..200) assertEquals(i, RoomCore.validSpeed(i / 100.0))
    }

    @Test
    fun changeOfLeaderDuringWarmupDoesNotStartTheSongEarly() {
        for (playing in listOf(false, true)) {
            val next = ok(RoomCore.apply(room().copy(playing = playing), "host", RoomOp.Next, 2000))
            val delegated = ok(RoomCore.apply(next, "host", RoomOp.LeaderSet("ann"), 2001))
            val returned = ok(RoomCore.apply(delegated, "ann", RoomOp.Leave, 2002))
            assertEquals(if (playing) next.anchor else RoomAnchor(2001, 0), delegated.anchor)
            assertEquals(if (playing) next.anchor else RoomAnchor(2002, 0), returned.anchor)
            assertEquals(0L, RoomCore.anchorPosition(returned, next.anchor.serverTs))
        }
    }

    @Test
    fun leaderLeavesThenHostLeaves() {
        val r = ok(RoomCore.apply(room(), "host", RoomOp.LeaderSet("dj"), 2000))
        val left = ok(RoomCore.apply(r, "dj", RoomOp.Leave, 3000))
        assertEquals("host", left.leader)
        assertEquals(emptyList(), left.djs)
        val closed = ok(RoomCore.apply(left, "host", RoomOp.Leave, 3000))
        assertTrue(closed.closed)
        assertFalse(closed.playing)
        assertFalse(closed.members.any { it.username == "host" })
        assertEquals(RoomError.Closed, err(closed, "ann", RoomOp.Suggest("x")))
    }

    @Test
    fun plainDjLeavesAndLosesDjRole() {
        val r = room()
        val left = ok(RoomCore.apply(r, "dj", RoomOp.Leave, 3000))
        assertEquals(emptyList(), left.djs)
        assertEquals(r.leader, left.leader)
        assertEquals(r.rev + 1, left.rev)
        assertFalse(left.members.any { it.username == "dj" })
    }

    @Test
    fun freeFourDeepEight() {
        var r = room()
        r = ok(RoomCore.apply(r, "n4", RoomOp.Join(m("n4")), 1))
        assertEquals(RoomError.Full, err(r, "n5", RoomOp.Join(m("n5"))))
        val deep = RoomCore.apply(r, "n5", RoomOp.Join(m("n5")), 1, RoomCore.limit(hostHasDeep = true))
        assertNotNull(deep.roomOrNull)
        assertEquals(listOf(4, 8), listOf(RoomCore.limit(hostHasDeep = false), RoomCore.limit(hostHasDeep = true)))
    }

    @Test
    fun memberLimitAndRejoin() {
        var r = room()
        assertEquals(RoomError.Noop, err(r, "ann", RoomOp.Join(m("ann"))))
        assertEquals(RoomError.Forbidden, err(r, "x", RoomOp.Join(m("y"))))
        r = ok(RoomCore.apply(r, "n4", RoomOp.Join(m("n4")), 1, 4))
        val fifth = RoomCore.apply(r, "n5", RoomOp.Join(m("n5")), 1, 4)
        assertEquals(RoomError.Full, fifth.errorOrNull, "пятый зашёл в комнату на четверых")
    }

    @Test
    fun pauseAndResume() {
        var r = ok(RoomCore.apply(room(), "host", RoomOp.Play(0), 1000))
        assertEquals(3000L, RoomCore.anchorPosition(r, 4000))
        r = ok(RoomCore.apply(r, "host", RoomOp.Pause(3000), 4000))
        assertEquals(3000L, RoomCore.anchorPosition(r, 9000))
        r = ok(RoomCore.apply(r, "host", RoomOp.Play(), 9000))
        assertEquals(4000L, RoomCore.anchorPosition(r, 10_000))
    }

    @Test
    fun nextStartsAfterWarmup() {
        val playing = ok(RoomCore.apply(room(), "host", RoomOp.Play(), 1000))
        val r = ok(RoomCore.apply(playing, "host", RoomOp.Next, 5000))
        assertEquals(1, r.pos)
        assertEquals(RoomAnchor(5000 + RoomCore.START_DELAY_MS, 0), r.anchor)
        assertEquals(0L, RoomCore.anchorPosition(r, 5000))
        assertEquals(200L, RoomCore.anchorPosition(r, 5000 + RoomCore.START_DELAY_MS + 200))
    }

    @Test
    fun prevRestartsOrGoesBack() {
        var r = ok(RoomCore.apply(room(), "host", RoomOp.Jump(2), 0))
        r = ok(RoomCore.apply(r, "host", RoomOp.Seek(60_000), 1000))
        val restart = ok(RoomCore.apply(r, "host", RoomOp.Prev, 1000))
        assertEquals(2, restart.pos)
        assertEquals(0L, restart.anchor.position)
        assertEquals(1, ok(RoomCore.apply(restart, "host", RoomOp.Prev, 1000)).pos)
        assertEquals(RoomError.BadIndex, err(r, "host", RoomOp.Next))
    }

    @Test
    fun queueEditKeepsPlayingTrack() {
        var r = ok(RoomCore.apply(room(), "host", RoomOp.Jump(1), 0))
        r = ok(RoomCore.apply(r, "dj", RoomOp.QueueAdd("sc:9"), 0))
        assertEquals(RoomItem("sc:9", "dj", "r${r.rev}"), r.queue.last())
        assertEquals(RoomError.BadIndex, err(r, "dj", RoomOp.QueueRemove(1)))
        r = ok(RoomCore.apply(r, "dj", RoomOp.QueueRemove(0), 0))
        assertEquals("ym:2", r.queue[r.pos].ref)
        assertEquals(0, r.pos)
        r = ok(RoomCore.apply(r, "dj", RoomOp.QueueMove(2, 0), 0))
        assertEquals(listOf("sc:9", "ym:2", "sc:3"), r.queue.map { it.ref })
        assertEquals("ym:2", r.queue[r.pos].ref)
    }

    @Test
    fun movedPos() {
        assertEquals(0, RoomCore.movedPos(2, 2, 0))
        assertEquals(1, RoomCore.movedPos(2, 0, 3))
        assertEquals(3, RoomCore.movedPos(2, 4, 1))
        assertEquals(2, RoomCore.movedPos(2, 3, 4))
    }

    @Test
    fun suggestAndClose() {
        val r = room()
        assertEquals(RoomError.Noop, err(r, "ann", RoomOp.Suggest("sc:7")))
        assertEquals(RoomError.Forbidden, err(r, "dj", RoomOp.Close))
        assertTrue(ok(RoomCore.apply(r, "host", RoomOp.Close, 0)).closed)
    }

    @Test
    fun repeatedEntriesKeepTheirIdsAndPositionAcrossSnapshotsAndMoves() {
        for (size in listOf(0, 1, 255, 1000)) {
            val room = RoomCore.newRoom("r", m("host"), List(size) { "sc:1" }, 5000).copy(
                pos = if (size > 36) 36 else 0,
                anchor = RoomAnchor(5000, if (size > 36) 31_000 else 0),
            )
            val json = SonarJson.encodeToString(Room.serializer(), room)
            val restored = SonarJson.decodeFromString<Room>(json)
            assertEquals(room, restored)
            assertEquals(List(size) { "q$it" }, restored.queue.map { it.entryId })
            if (size > 36) {
                val moved = ok(RoomCore.apply(restored, "host", RoomOp.QueueMove(0, size - 1), 6000))
                assertEquals("q36", moved.queue[moved.pos].entryId)
                assertEquals(31_000L, RoomCore.anchorPosition(moved, 6000))
            }
            if (size == 1000) assertEquals(RoomError.Full, err(restored, "host", RoomOp.QueueAdd("sc:1")))
        }
        val almost = RoomCore.newRoom("r", m("host"), List(999) { "sc:1" }, 0)
        val full = ok(RoomCore.apply(almost, "host", RoomOp.QueueAdd("sc:1"), 0))
        assertEquals("r2", full.queue.last().entryId)
        assertEquals(1000, full.queue.map { it.entryId }.toSet().size)
        assertEquals(RoomError.Full, err(full, "host", RoomOp.QueueAdd("sc:1")))
    }

    @Test
    fun onlyHostClearsQueueWithoutClosingRoom() {
        val before = room().copy(leader = "ann", playing = true, pos = 2, anchor = RoomAnchor(1, 31_000))
        for (user in listOf("dj", "ann")) assertEquals(RoomError.Forbidden, err(before, user, RoomOp.QueueClear))
        val cleared = ok(RoomCore.apply(before, "host", RoomOp.QueueClear, 7000))
        assertEquals(before.copy(queue = emptyList(), pos = 0, playing = false,
            anchor = RoomAnchor(7000, 0), rev = before.rev + 1), cleared)
        assertEquals(RoomError.Noop, err(cleared, "host", RoomOp.QueueClear))
        val stopped = ok(RoomCore.apply(cleared.copy(playing = true), "host", RoomOp.QueueClear, 8000))
        assertFalse(stopped.playing)
        assertEquals(RoomAnchor(8000, 0), stopped.anchor)
    }

    @Test
    fun snapshotOnlyNewer() {
        val r = room()
        val newer = r.copy(rev = r.rev + 1, pos = 2)
        assertEquals(newer, RoomCore.accept(r, newer))
        assertEquals(newer, RoomCore.accept(newer, r))
        assertEquals(r, RoomCore.accept(null, r))
        val other = r.copy(id = "other", rev = 0)
        assertEquals("other", RoomCore.accept(r, other).id)
    }

    @Test
    fun snapshotDecodesPcJson() {
        val json = """{"id":"r","host":"h","leader":"h","djs":[],"members":[{"username":"h","display_name":null,"avatar_url":null}],"queue":[{"ref":"sc:1","added_by":"h"}],"pos":0,"playing":true,"anchor":{"server_ts_ms":5,"position_ms":7},"rev":3,"closed":false}"""
        val room = SonarJson.decodeFromString<Room>(json)
        assertEquals(RoomAnchor(5, 7), room.anchor)
        assertEquals("h", room.queue.firstOrNull()?.addedBy)
        assertNull(room.queue.single().entryId)
        assertEquals(1.0, room.rate)
        assertFalse(RoomCore.canChangeSpeed(room, "h"))
        assertEquals(RoomError.Incompatible, err(room, "h", RoomOp.SpeedSet(1.25)))
    }

    @Test
    fun snapshotEncodesSnakeCaseNames() {
        val text = SonarJson.encodeToString(Room.serializer(), RoomCore.newRoom("r", RoomMember("h", "Аш"), listOf("sc:1"), 5))
        assertTrue("\"server_ts_ms\":5" in text && "\"position_ms\":0" in text, text)
        assertTrue("\"added_by\":\"h\"" in text && "\"display_name\":\"Аш\"" in text, text)
        assertTrue("\"entry_id\":\"q0\"" in text, text)
        assertEquals(RoomCore.newRoom("r", RoomMember("h", "Аш"), listOf("sc:1"), 5), SonarJson.decodeFromString<Room>(text))
    }

    @Test
    fun opNamesMatchProtocol() {
        assertEquals("queue.add", RoomOp.QueueAdd("a").name)
        assertEquals("leader.set", RoomOp.LeaderSet("a").name)
        assertEquals("dj.set", RoomOp.DjSet("a", true).name)
        assertEquals("not_member", RoomError.NotMember.code)
    }

    @Test
    fun errorsHaveTranslatedMessages() {
        val keys = listOf(RoomError.Closed, RoomError.Forbidden, RoomError.Full, RoomError.NotMember, RoomError.BadIndex, RoomError.NoUser)
            .mapNotNull { it.message } + RoomRole.entries.map { it.title }
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        for (lang in Lang.translated) {
            val dictionary = File(dir, "${lang.code}.json").inputStream().use(I18n::parseDictionary)
            for (key in keys) assertTrue(key in dictionary, "${lang.code}: нет перевода «$key»")
        }
        assertNull(RoomError.Noop.message)
    }
}
