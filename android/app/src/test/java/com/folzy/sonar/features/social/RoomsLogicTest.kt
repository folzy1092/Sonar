package com.folzy.sonar.features.social

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.Room
import com.folzy.sonar.core.rooms.RoomAnchor
import com.folzy.sonar.core.rooms.RoomItem
import com.folzy.sonar.core.rooms.RoomLimit
import com.folzy.sonar.core.rooms.RoomMember
import com.folzy.sonar.core.rooms.RoomOp
import com.folzy.sonar.core.rooms.RoomSuggestion
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.features.player.RoomControls
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class RoomsLogicTest {
    private fun member(name: String, display: String? = null) = RoomMember(name, display)

    private fun room(
        host: String = "ann",
        leader: String = host,
        djs: List<String> = emptyList(),
        members: List<RoomMember> = listOf(member("ann"), member("bob"), member("cat")),
        queue: List<RoomItem> = listOf(RoomItem("sc:1", "ann"), RoomItem("sc:2", "bob"), RoomItem("sc:3", "cat")),
        pos: Int = 1,
        playing: Boolean = false,
        anchor: RoomAnchor = RoomAnchor(10_000, 5_000),
        closed: Boolean = false,
    ) = Room("r1", host, leader, djs, members, queue, pos, playing, anchor, rev = 1, closed = closed)

    private fun track(ref: String, durationMs: Int = 200_000) =
        Track(ref = ref, title = "Песня $ref", artist = "Артист", durationMs = durationMs, coverUrl = "http://c/$ref.jpg")

    private val names = { u: String -> if (u == "bob") "Боб" else u }

    @Test
    fun `resync button is for listeners only`() {
        assertTrue(RoomsLogic.canResync(room(), "bob")) // ведёт ann
        assertTrue(RoomsLogic.canResync(room(leader = "bob"), "cat"))
        assertFalse(RoomsLogic.canResync(room(), "ann")) // я ведущий
        assertTrue(RoomsLogic.canResync(room(), "ann", personal = true))
        assertFalse(RoomsLogic.canResync(room(leader = "bob"), "bob"))
        assertFalse(RoomsLogic.canResync(room(), "zed")) // не участник
    }

    @Test
    fun clearRequiresTheSameOpenQueueAndHostAsInConfirmation() {
        val shown = room()
        assertTrue(RoomsLogic.mayConfirmClear(shown, shown, shown.host))
        assertFalse(RoomsLogic.mayConfirmClear(shown, shown, "zed"))
        assertFalse(RoomsLogic.mayConfirmClear(shown, shown.copy(id = "other"), shown.host))
        assertFalse(RoomsLogic.mayConfirmClear(shown, shown.copy(rev = shown.rev + 1), shown.host))
        assertFalse(RoomsLogic.mayConfirmClear(shown, shown.copy(queue = emptyList()), shown.host))
        assertFalse(RoomsLogic.mayConfirmClear(shown, shown.copy(closed = true), shown.host))
        assertFalse(RoomsLogic.mayConfirmClear(shown, null, shown.host))
    }

    @Test
    fun `resync button is hidden when there is nothing to play`() {
        assertFalse(RoomsLogic.canResync(room(queue = emptyList(), pos = 0), "bob"))
        assertFalse(RoomsLogic.canResync(room(closed = true), "bob"))
    }

    @Test
    fun `content follows iPhone order of conditions`() {
        assertEquals(RoomsLogic.Content.Unavailable, RoomsLogic.content(false, room(), true))
        assertEquals(RoomsLogic.Content.Room, RoomsLogic.content(true, room(), false))
        assertEquals(RoomsLogic.Content.Closed, RoomsLogic.content(true, room(closed = true), false))
        assertEquals(RoomsLogic.Content.Loading, RoomsLogic.content(true, null, false))
        assertEquals(RoomsLogic.Content.NoRoom, RoomsLogic.content(true, null, true))
    }

    @Test
    fun `unavailable text depends on offline`() {
        assertEquals("Офлайн: сообщество недоступно", RoomsLogic.unavailable(true).title)
        assertEquals("Нужен вход в аккаунт", RoomsLogic.unavailable(false).title)
        assertTrue(RoomsLogic.unavailable(true).footer.startsWith("Выключи офлайн-режим"))
        assertTrue(RoomsLogic.unavailable(false).footer.startsWith("Войди в аккаунт Sonar"))
    }

    @Test
    fun `room title names the host or says my room`() {
        assertEquals("Моя комната", RoomsLogic.roomTitle(null, names))
        assertEquals("Комната Боб", RoomsLogic.roomTitle(room(host = "bob"), names))
    }

    @Test
    fun `capacity is deep only for my own deep room or an already big one`() {
        val limit = RoomLimit(free = 4, deep = 8)
        assertEquals(4, RoomsLogic.capacity(limit, room(), me = "ann", meHasDeep = false))
        assertEquals(8, RoomsLogic.capacity(limit, room(), me = "ann", meHasDeep = true))
        // Deep у меня, но комната чужая — своих мест она не прибавляет
        assertEquals(4, RoomsLogic.capacity(limit, room(), me = "bob", meHasDeep = true))
        val five = (1..5).map { member("u$it") }
        assertEquals(8, RoomsLogic.capacity(limit, room(members = five), me = "bob", meHasDeep = false))
    }

    @Test
    fun `invitable drops friends already in the room`() {
        val friends = listOf(FriendMember("bob"), FriendMember("dan", "Дэн"), FriendMember("eve"))
        assertEquals(listOf("dan", "eve"), RoomsLogic.invitable(room(), friends).map { it.username })
        assertTrue(RoomsLogic.invitable(room(), null).isEmpty())
    }

    @Test
    fun `full room wins and only the successful empty list means nobody`() {
        val friends = listOf(FriendMember("dan"))
        assertEquals(RoomsLogic.InviteState.Full, RoomsLogic.inviteState(room(), 3, null, loading = false, failed = true))
        assertEquals(RoomsLogic.InviteState.Nobody, RoomsLogic.inviteState(room(), 4, emptyList(), loading = false, failed = false))
        assertEquals(RoomsLogic.InviteState.Nobody, RoomsLogic.inviteState(room(), 4, listOf(FriendMember("bob")), loading = false, failed = false))
        assertEquals(RoomsLogic.InviteState.Friends(friends), RoomsLogic.inviteState(room(), 4, friends, loading = false, failed = false))
    }

    @Test
    fun `first load, failure and retry are distinct`() {
        assertEquals(RoomsLogic.InviteNotice.Loading, RoomsLogic.inviteState(room(), 4, null, loading = false, failed = false))
        assertEquals(RoomsLogic.InviteNotice.Failed, RoomsLogic.inviteState(room(), 4, null, loading = false, failed = true))
        assertEquals(RoomsLogic.InviteNotice.Loading, RoomsLogic.inviteState(room(), 4, null, loading = true, failed = true))
        assertEquals(RoomsLogic.InviteNotice.Failed, RoomsLogic.inviteState(room(), 4, emptyList(), loading = false, failed = true))
    }

    @Test
    fun `cached invitees stay available alongside a refresh error`() {
        val guest = FriendMember("dan")
        val cached = listOf(FriendMember("bob"), guest)
        assertEquals(
            RoomsLogic.InviteState.Friends(listOf(guest), RoomsLogic.InviteNotice.Failed),
            RoomsLogic.inviteState(room(), 4, cached, loading = false, failed = true),
        )
        assertEquals(
            RoomsLogic.InviteState.Friends(listOf(guest), RoomsLogic.InviteNotice.Loading),
            RoomsLogic.inviteState(room(), 4, cached, loading = true, failed = true),
        )
    }

    @Test
    fun `friend name falls back to username`() {
        assertEquals("Дэн", RoomsLogic.friendName(FriendMember("dan", "Дэн")))
        assertEquals("dan", RoomsLogic.friendName(FriendMember("dan")))
    }

    @Test
    fun `current track is looked up by queue position`() {
        val tracks = mapOf("sc:2" to track("sc:2"))
        assertEquals("sc:2", RoomsLogic.currentTrack(room(pos = 1), tracks)?.ref)
        assertNull(RoomsLogic.currentTrack(room(pos = 0), tracks))
        assertNull(RoomsLogic.currentTrack(room(pos = 9), tracks))
        assertNull(RoomsLogic.currentTrack(room(queue = emptyList(), pos = 0), tracks))
        assertEquals("—", RoomsLogic.trackTitle(null))
        assertEquals("", RoomsLogic.trackArtist(null))
    }

    @Test
    fun `position follows anchor while playing and is capped by duration`() {
        val t = track("sc:2", durationMs = 60_000)
        assertEquals(5_000, RoomsLogic.position(room(playing = false), t, serverNow = 50_000))
        assertEquals(25_000, RoomsLogic.position(room(playing = true), t, serverNow = 30_000))
        assertEquals(60_000, RoomsLogic.position(room(playing = true), t, serverNow = 500_000))
        // карточки трека ещё нет — длительности нет, позиция 0
        assertEquals(0, RoomsLogic.position(room(playing = true), null, serverNow = 30_000))
    }

    @Test
    fun `progress is clamped and survives zero duration`() {
        assertEquals(0.5f, RoomsLogic.progress(30_000, 60_000))
        assertEquals(1f, RoomsLogic.progress(90_000, 60_000))
        assertEquals(0f, RoomsLogic.progress(0, 0))
    }

    @Test
    fun `clock shows minutes and two digit seconds`() {
        assertEquals("0:00", RoomsLogic.clock(0))
        assertEquals("0:09", RoomsLogic.clock(9_999))
        assertEquals("1:05", RoomsLogic.clock(65_000))
        assertEquals("61:01", RoomsLogic.clock(3_661_000))
        assertEquals("1:05 / 3:20", RoomsLogic.timeLine(65_000, 200_000))
    }

    @Test
    fun roomTransportShowsTheDifferenceBetweenGuestHoldAndHostPause() {
        val initial = room(playing = true, leader = "cat", djs = listOf("bob")).copy(speed = 1.15)
        val listener = RoomControls(initial, "bob", false)
        assertTrue(listener.playing)
        assertTrue(listener.canToggle)
        assertFalse(listener.canSeek)
        assertNull(listener.speedRestriction)
        assertEquals("В комнате 1,15×", listener.speedLabel())
        val leader = RoomControls(initial, "cat", false)
        assertTrue(leader.canSeek && leader.canPrevious && leader.canNext)
        assertEquals("Скорость меняет хост или диджей", leader.speedRestriction)
        val paused = initial.copy(playing = false)
        val waiting = RoomControls(paused, "bob", false)
        assertEquals("Хост поставил на паузу", waiting.pauseNote)
        assertFalse(waiting.canToggle)
        assertTrue(RoomControls(paused, "ann", false).canToggle)
        val held = RoomControls(paused, "bob", true)
        assertTrue(held.canToggle)
        assertEquals("Пауза у тебя", held.pauseNote)
        assertEquals("Вернуться в эфир", held.toggleLabel)
        assertFalse(held.copy(room = initial).playing)
        val oldServer = RoomControls(room(), "ann", false)
        assertEquals("В комнате 1,00×", oldServer.speedLabel())
        assertEquals("Эта комната не поддерживает смену скорости", oldServer.speedRestriction)
        assertFalse(RoomControls(room(queue = emptyList()), "ann", false).canToggle)
    }

    @Test
    fun `now playing footer tells who holds the remote`() {
        assertEquals("Пульт у тебя: пауза и перемотка — у всех сразу", RoomsLogic.nowPlayingFooter(room(), "ann", names))
        assertEquals("Пультом управляет ann", RoomsLogic.nowPlayingFooter(room(), "bob", names))
        assertEquals("Пульт у тебя: пауза и перемотка — у всех сразу", RoomsLogic.nowPlayingFooter(room(leader = "bob"), "ann", names))
        assertEquals("Ты выбираешь треки и перематываешь для всех. Пауза только у тебя.",
            RoomsLogic.nowPlayingFooter(room(leader = "bob"), "bob", names))
    }

    @Test
    fun `members title counts members and capacity`() {
        assertEquals("Участники · 3 / 4", RoomsLogic.membersTitle(room(), 4))
    }

    @Test
    fun `roles and subtitles`() {
        val r = room(host = "ann", leader = "bob", djs = listOf("cat"))
        assertEquals("Хост", RoomsLogic.roleText(r, "ann"))
        assertEquals("Лидер", RoomsLogic.roleText(r, "bob"))
        assertEquals("Диджей", RoomsLogic.roleText(r, "cat"))
        assertEquals("Слушатель", RoomsLogic.roleText(room(), "bob"))
        assertEquals("", RoomsLogic.roleText(room(), "stranger"))
        // хост отдал пульт — это видно в подписи
        assertEquals("Хост · пульт отдан", RoomsLogic.memberSubtitle(r, "ann"))
        assertEquals("Лидер", RoomsLogic.memberSubtitle(r, "bob"))
        assertEquals("Хост", RoomsLogic.memberSubtitle(room(), "ann"))
    }

    @Test
    fun `only host may manage roles and may make leader a dj`() {
        val r = room(host = "ann", leader = "bob")
        val ann = member("ann")
        val bob = member("bob")
        val cat = member("cat")
        assertTrue(RoomsLogic.canGiveRoles(r, "ann", ann))
        assertTrue(RoomsLogic.canGiveRoles(r, "ann", bob))
        assertFalse(RoomsLogic.canGiveRoles(r, "bob", cat))
        assertFalse(RoomsLogic.canGiveRoles(r, "cat", ann))
        assertFalse(RoomsLogic.canToggleDj(r, ann))
        assertTrue(RoomsLogic.canToggleDj(r, cat))
        assertTrue(RoomsLogic.isDj(room(djs = listOf("cat")), "cat"))
        assertFalse(RoomsLogic.isDj(room(), "cat"))
    }

    @Test
    fun `host closes the room, others leave`() {
        assertTrue(RoomsLogic.leaveClosesRoom(room(), "ann"))
        assertFalse(RoomsLogic.leaveClosesRoom(room(), "bob"))
    }

    @Test
    fun `queue add means add for editors and suggest for the rest`() {
        assertEquals("Добавить, что играет у меня", RoomsLogic.queueAddTitle(true))
        assertEquals("Предложить, что играет у меня", RoomsLogic.queueAddTitle(false))
        assertEquals(RoomOp.QueueAdd("sc:9"), RoomsLogic.queueAddOp(true, "sc:9"))
        assertEquals(RoomOp.Suggest("sc:9"), RoomsLogic.queueAddOp(false, "sc:9"))
    }

    @Test
    fun `suggestion lines name the author and the artist when the track is known`() {
        val s = RoomSuggestion(by = "bob", ref = "sc:9")
        assertEquals("sc:9", RoomsLogic.suggestionTitle(s, null))
        assertEquals("Боб предлагает", RoomsLogic.suggestionSubtitle(s, null, names))
        val t = track("sc:9")
        assertEquals("Песня sc:9", RoomsLogic.suggestionTitle(s, t))
        assertEquals("Боб предлагает · Артист", RoomsLogic.suggestionSubtitle(s, t, names))
    }

    @Test
    fun `queue row for the leader jumps, current and played rows differ`() {
        val r = room(host = "ann", pos = 1)
        val past = RoomsLogic.queueRow(r, 0, r.queue[0], track("sc:1"), "ann", names)
        assertTrue(past.played)
        assertFalse(past.current)
        assertTrue(past.canJump)
        assertTrue(past.canRemove)
        assertEquals("Артист · Ты", past.subtitle)
        assertEquals("Песня sc:1", past.title)

        val now = RoomsLogic.queueRow(r, 1, r.queue[1], track("sc:2"), "ann", names)
        assertTrue(now.current)
        assertFalse(now.played)
        assertFalse(now.canJump)
        assertFalse(now.canRemove)
        assertEquals("Артист · Боб", now.subtitle)
    }

    @Test
    fun `queue row for a plain listener is read only and falls back to ref without a card`() {
        val r = room(host = "ann", pos = 0)
        val row = RoomsLogic.queueRow(r, 2, r.queue[2], null, "bob", names)
        assertEquals("sc:3", row.title)
        assertEquals(" · cat", row.subtitle)
        assertNull(row.coverUrl)
        assertFalse(row.canJump)
        assertFalse(row.canRemove)
    }

    @Test
    fun `dj may edit the queue but not jump`() {
        val r = room(host = "ann", djs = listOf("bob"), pos = 0)
        val row = RoomsLogic.queueRow(r, 2, r.queue[2], null, "bob", names)
        assertFalse(row.canJump)
        assertTrue(row.canRemove)
    }
}
