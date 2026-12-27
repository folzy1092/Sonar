package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.app.root.miniPlayerState
import com.folzy.sonar.app.root.projectMiniPlayer
import com.folzy.sonar.features.player.RoomControls
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.core.model.string
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/**
 * Живая комната (`RoomLive`) — те же случаи, что iPhone `RoomLiveTests` и ПК `room-live.test.ts`: предсказание и откат,
 * чужой снимок поверх неподтверждённого, `not_member`, повтор `leave` после переподключения, автопереход только у лидера.
 * Сеть, часы и таймеры — подделки: время идёт, только когда тест сам «стреляет» таймером; фоновые шаги идут в
 * тестовом планировщике (`settle` = `runCurrent`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomLiveTest {
    // --- стенд

    private class FakeTimer(val ms: Long, val work: () -> Unit) {
        var cancelled = false
        var fired = false
    }

    private class Follower : RoomFollower {
        val followed = mutableListOf<Room>()
        var stops = 0
        var resyncs = 0
        var pauses = 0

        override fun pauseLocally() {
            pauses++
        }

        override fun follow(room: Room) {
            followed += room
        }

        override fun resyncNow() {
            resyncs += 1
        }

        override fun stop() {
            stops += 1
        }
    }

    private class Rig(scope: CoroutineScope) : RoomLiveDeps {
        var me = "host"
        var generation = 1L
        var onLimits: suspend () -> Unit = {}
        var onList: suspend () -> Unit = {}
        var onEnter: suspend (String, String) -> Room = { _, _ -> error("unexpected enter") }
        var onRemove: suspend (String, String, Int) -> Room = { _, _, _ -> error("unexpected remove") }
        override suspend fun removeMember(id: String, username: String, rev: Int) = onRemove(id, username, rev)
        var onAccess: suspend (String, JsonObject?) -> RoomAccess = { _, _ -> error("unexpected access") }
        override suspend fun enter(id: String, password: String, blend: Boolean) = onEnter(id, password)
        override suspend fun roomAccess(id: String, body: JsonObject?) = onAccess(id, body)
        var usable = true
        var localNow = 1000L
        val sent = mutableListOf<String>()
        var sendError: Throwable? = null
        var beforeSend: suspend (String) -> Unit = {}
        var rooms: List<Room> = emptyList()
        var invites: List<RoomInvite> = emptyList()
        val timers = mutableListOf<FakeTimer>()
        val said = mutableListOf<String>()
        val saidActions = mutableListOf<List<RoomToastAction>>()
        var blend = false
        var socketOn = false
        var listCalls = 0
        var listError: Throwable? = null
        val keep = mutableListOf<Boolean>()
        val tracks = mutableMapOf<String, Track>()
        var created: Room? = null
        var createDelayMs = 0L
        val attempts = mutableListOf<RoomSeed>()
        var failAfterPart = false
        var onPart: () -> Unit = {}
        var onFinish: () -> Unit = {}
        val follower = Follower()
        val live = RoomLive(this, scope, follower)

        override fun me() = me
        override fun ownerGeneration() = generation

        override fun usable() = usable

        override fun localNow() = localNow

        override suspend fun send(text: String) {
            sendError?.let { throw it }
            beforeSend(text)
            sent += text
        }

        override suspend fun list(): RoomList {
            listCalls += 1
            val result = RoomList(rooms, invites)
            onList()
            listError?.let { throw it }
            return result
        }

        override suspend fun limits(): RoomLimit? {
            onLimits()
            return RoomLimit(3, 6, blend)
        }

        override suspend fun create(invite: List<String>): Room {
            delay(createDelayMs)
            return created ?: throw ApiError(409, "already_open", "")
        }

        override suspend fun createFromQueue(seed: RoomSeed, current: () -> Boolean): Room? {
            attempts += seed
            return seed.send(current, part = { part ->
                onPart()
                if (failAfterPart) throw IOException("offline")
                part
            }, finish = {
                onFinish()
                create(seed.invite)
            })
        }

        override suspend fun invite(room: String, username: String) = true

        override fun after(ms: Long, work: () -> Unit): () -> Unit {
            val timer = FakeTimer(ms, work)
            timers += timer
            return { timer.cancelled = true }
        }

        override suspend fun pause(ms: Long) = delay(ms)

        override suspend fun fetchTracks(refs: List<String>): Map<String, Track> =
            refs.mapNotNull { ref -> tracks[ref]?.let { ref to it } }.toMap()

        override fun keepSocket(on: Boolean) {
            keep += on
        }

        override fun connected() = socketOn

        override fun say(text: String, actions: List<RoomToastAction>) {
            said += text
            saidActions += actions
        }

        fun fire(ms: Long) {
            for (timer in timers.toList()) {
                if (timer.ms == ms && !timer.cancelled && !timer.fired) {
                    timer.fired = true
                    timer.work()
                }
            }
        }

        val liveTimers: List<FakeTimer> get() = timers.filter { !it.cancelled && !it.fired }

        val sentTypes: List<String> get() = sent.mapNotNull { obj(it)["type"]?.string }

        /** Типы операций, ушедших в `room.op`. */
        val sentOps: List<String>
            get() = sent.mapNotNull { text ->
                val o = obj(text)
                if (o["type"]?.string != "room.op") null else o["op"]?.jsonObject?.get("type")?.string
            }
    }

    private companion object {
        fun obj(text: String): JsonObject = SonarJson.parseToJsonElement(text).jsonObject

        fun makeTrack(ref: String, title: String, durationMs: Int = 0) =
            Track(ref = ref, title = title, artist = "Артист", durationMs = durationMs)

        fun room(
            host: String = "host",
            leader: String? = null,
            members: List<String> = emptyList(),
            queue: List<String> = listOf("sc:1", "sc:2"),
            playing: Boolean = false,
            rev: Int = 1,
        ): Room {
            val r = RoomCore.newRoom("r1", RoomMember(host), queue, 1000)
            return r.copy(
                members = r.members + members.map { RoomMember(it) },
                playing = playing,
                rev = rev,
                leader = leader ?: r.leader,
            )
        }

        fun state(room: Room): String =
            """{"type":"room.state","room":${SonarJson.encodeToString(Room.serializer(), room)}}"""

        fun checked(room: Room, key: String): String =
            """{"pause_check":"$key",${state(room).drop(1)}"""
    }

    private fun TestScope.settle() = runCurrent()

    /** Стенд с уже открытой моей комнатой (она пришла из REST). */
    private suspend fun TestScope.joined(source: Room? = null): Rig {
        val rig = Rig(backgroundScope)
        rig.rooms = listOf(source ?: room())
        rig.live.load()
        settle()
        return rig
    }

    @Test
    fun blendRequiresAdvertisedProtocolAndDeepHostWithoutElevatingGuest() = runTest {
        val source = blendRoom().copy(blend = null)
        val offer = RoomBlendCommand.Offer("r2", "r3", 30000, 30000)
        val old = joined(source)
        old.socketOn = true
        old.live.hostBlendAllowed = { true }
        old.live.hostBlend(source, offer)
        settle()
        assertTrue(old.sentOps.isEmpty())
        assertEquals("2", obj(old.sent.first())["transport_version"].toString())
        val rig = Rig(backgroundScope).apply {
            blend = true
            socketOn = true
            rooms = listOf(source)
        }
        rig.live.load()
        rig.live.hostBlend(source, offer)
        settle()
        assertTrue(rig.sentOps.isEmpty())
        assertEquals("3", obj(rig.sent.first())["transport_version"].toString())
        rig.live.hostBlendAllowed = { true }
        rig.live.hostBlend(source, offer)
        settle()
        assertEquals(listOf("blend.offer"), rig.sentOps)
        val message = obj(rig.sent.last())
        assertEquals("9", message["client_rev"].toString())
        assertEquals(setOf("type", "a", "b", "version", "a_end_ms", "b_end_ms", "b_in_ms", "duration_ms"),
            message.getValue("op").jsonObject.keys)
        assertEquals(source, rig.live.room.value)
        val plan = blendRoom().copy(rev = 10)
        rig.live.onState(plan)
        rig.live.hostBlend(source, offer)
        rig.live.hostBlend(plan, RoomBlendCommand.Start("b9"))
        settle()
        assertEquals(1, rig.sentOps.size)
        val prepared = plan.copy(rev = 11, blend = plan.blend!!.copy(ready = listOf("host", "guest")))
        rig.live.onState(prepared)
        rig.live.hostBlend(prepared, RoomBlendCommand.Start("b9"))
        settle()
        assertEquals("blend.start", rig.sentOps.last())
        rig.live.hostBlendAllowed = { false }
        rig.live.hostBlend(prepared, RoomBlendCommand.Cancel("b9"))
        settle()
        assertEquals("blend.cancel", rig.sentOps.last())
    }

    @Test
    fun guestRetriesLocalReadyUntilRevisionChangesAndStopsOnAccountChange() = runTest {
        val room = blendRoom()
        val rig = Rig(backgroundScope).apply {
            blend = true
            socketOn = true
            me = "guest"
            rooms = listOf(room)
        }
        rig.live.load()
        rig.live.hostBlendAllowed = { true }
        rig.live.hostBlend(room, RoomBlendCommand.Cancel("b9"))
        rig.live.blendReady(room, true)
        settle()
        rig.fire(3000)
        settle()
        assertEquals(listOf("blend.ready", "blend.ready"), rig.sentOps)
        val ack = room.copy(rev = room.rev + 1, blend = room.blend!!.copy(ready = listOf("guest")))
        rig.live.onState(ack)
        rig.live.blendReady(ack, true)
        rig.fire(3000)
        settle()
        assertEquals(2, rig.sentOps.size)
        rig.live.blendReady(ack, false)
        settle()
        assertEquals("false", obj(rig.sent.last()).getValue("op").jsonObject["ready"].toString())
        rig.generation++
        rig.fire(3000)
        settle()
        assertEquals(3, rig.sentOps.size)
    }

    @Test
    fun unsupportedArmedPlanCannotRestartBWithAnOrdinaryNext() = runTest {
        val source = blendRoom("armed")
        val rig = Rig(backgroundScope).apply {
            socketOn = true
            rooms = listOf(source)
            tracks["sc:1"] = makeTrack("sc:1", "A", 30_000)
        }
        rig.live.load()
        settle()
        rig.fire(30_000)
        settle()
        assertTrue(rig.sentOps.isEmpty())
        assertNull(rig.follower.followed.last().blend)
    }

    @Test
    fun onlyLeaderFinishesArmedPairWithServerDurationAndRetriesLostFinish() = runTest {
        val source = blendRoom("armed").copy(leader = "guest")
        val rig = Rig(backgroundScope).apply {
            blend = true
            me = "guest"
            rooms = listOf(source)
            tracks["sc:1"] = makeTrack("sc:1", "A", 27_000)
        }
        rig.live.load()
        settle()
        rig.fire(27000)
        rig.fire(30000) // обрыв в момент конца A
        settle()
        assertTrue(rig.sentOps.isEmpty())
        rig.socketOn = true
        repeat(2) { rig.fire(3000); settle() }
        assertEquals(listOf("blend.finish", "blend.finish"), rig.sentOps)
        assertEquals(0, rig.live.room.value?.pos)
        rig.live.onState(source.copy(rev = 10, blend = null, pos = 1, anchor = RoomAnchor(31000, 7100)))
        rig.fire(3000)
        settle()
        assertEquals(2, rig.sentOps.size)
        assertEquals(1, rig.live.room.value?.pos)
    }

    // --- вход и предсказание

    @Test
    fun opensMyRoomFromListAndJoinsBySocket() = runTest {
        val rig = joined()
        assertEquals("r1", rig.live.room.value?.id)
        assertTrue(rig.live.loaded.value)
        assertEquals(listOf("room.join"), rig.sentTypes)
        assertEquals("r1", rig.follower.followed.last().id)
        assertEquals(true, rig.keep.last())
    }

    @Test
    fun predictionShownAtOnceAndSentWithClientRev() = runTest {
        val rig = joined()
        rig.live.op(RoomOp.Play())
        assertEquals(true, rig.live.room.value?.playing)
        settle()
        assertEquals(listOf("play"), rig.sentOps)
        val message = obj(rig.sent.last())
        assertEquals(1, message["client_rev"]?.jsonPrimitive?.int)
        assertEquals("r1", message["room"]?.string)
    }

    @Test
    fun predictionRollsBackAfterTTL() = runTest {
        val rig = joined()
        rig.live.op(RoomOp.Play())
        assertEquals(true, rig.live.room.value?.playing)
        rig.fire(RoomLive.PREDICT_TTL_MS)
        assertEquals(false, rig.live.room.value?.playing)
        assertEquals(false, rig.follower.followed.last().playing)
    }

    @Test
    fun predictionRollsBackOnServerError() = runTest {
        val rig = joined()
        rig.live.op(RoomOp.Play())
        rig.live.receive("""{"type":"room.error","room":"r1","code":"forbidden"}""")
        assertEquals(false, rig.live.room.value?.playing)
        assertEquals(RoomLive.roomErrorText("forbidden"), rig.said.last())
    }

    @Test
    fun predictionRollsBackWhenSendFails() = runTest {
        val rig = joined()
        rig.sendError = ApiError(0, "no_live", "")
        rig.live.op(RoomOp.Play())
        settle()
        assertEquals(false, rig.live.room.value?.playing)
        assertEquals(RoomLive.roomErrorText("no_live"), rig.said.last())
    }

    @Test
    fun operationWithoutRightsIsRefusedWithoutSending() = runTest {
        val rig = Rig(backgroundScope)
        rig.me = "ann"
        rig.rooms = listOf(room(members = listOf("ann")))
        rig.live.load()
        settle()
        val before = rig.sent.size
        rig.live.op(RoomOp.Play())
        settle()
        assertEquals(before, rig.sent.size)
        assertEquals(RoomLive.roomErrorText("forbidden"), rig.said.last())
        assertEquals(false, rig.live.room.value?.playing)
    }

    // --- чужие снимки

    @Test
    fun clearWaitsForServerAckAndCarriesTheConfirmedRevision() = runTest {
        val rig = joined()
        rig.live.op(RoomOp.QueueAdd("sc:9"))
        val predicted = assertNotNull(rig.live.room.value)
        assertTrue(rig.live.awaitingConfirmation.value)
        rig.live.op(RoomOp.QueueClear)
        settle()
        assertEquals(predicted, rig.live.room.value)
        assertEquals(listOf("queue.add"), rig.sentOps)
        rig.live.receive(state(predicted))
        assertFalse(rig.live.awaitingConfirmation.value)
        rig.live.op(RoomOp.QueueClear)
        settle()
        assertEquals(listOf("queue.add", "queue.clear"), rig.sentOps)
        assertEquals(predicted.rev, obj(rig.sent.last())["client_rev"]?.jsonPrimitive?.int)
        assertTrue(assertNotNull(rig.live.room.value).queue.isEmpty())
        rig.live.receive("""{"type":"room.error","room":"r1","code":"stale"}""")
        assertFalse(rig.live.awaitingConfirmation.value)
        assertEquals(RoomLive.roomErrorText("stale"), rig.said.last())
        val actual = predicted.copy(rev = predicted.rev + 1, queue = predicted.queue + RoomItem("sc:8", "host", "r3"))
        rig.live.receive(state(actual))
        assertEquals(actual, rig.live.room.value)
        assertEquals(listOf("queue.add", "queue.clear"), rig.sentOps)
    }

    @Test
    fun clearIsPredictedAndNextAdditionHasFreshIdWithoutAutoplay() = runTest {
        val rig = joined()
        val base = assertNotNull(rig.live.room.value)
        rig.live.op(RoomOp.QueueClear)
        val empty = assertNotNull(rig.live.room.value)
        assertTrue(empty.queue.isEmpty())
        assertFalse(empty.playing)
        assertEquals(base.members, empty.members)
        assertEquals(base.rev + 1, empty.rev)
        rig.live.op(RoomOp.QueueAdd(base.queue.first().ref))
        val next = assertNotNull(rig.live.room.value)
        assertEquals("r${base.rev + 2}", next.queue.single().entryId)
        assertFalse(next.playing)
        rig.live.receive(state(empty))
        assertEquals(next.queue, rig.live.room.value?.queue)
    }

    @Test
    fun foreignSnapshotKeepsUnconfirmedOperationOnTop() = runTest {
        val rig = joined()
        val base = assertNotNull(rig.live.room.value)
        rig.live.op(RoomOp.QueueAdd("sc:9"))
        rig.live.op(RoomOp.Play())
        assertEquals(3, rig.live.room.value?.queue?.size)
        assertEquals(true, rig.live.room.value?.playing)
        // сервер принял только первую операцию: rev вырос на 1, «play» ещё ждёт
        val snapshot = base.copy(queue = base.queue + RoomItem("sc:9", "host"), rev = 2)
        rig.live.receive(state(snapshot))
        assertEquals(3, rig.live.room.value?.queue?.size)
        assertEquals(true, rig.live.room.value?.playing)
        // подтвердили и «play»: предсказания нет, остаётся правда сервера
        rig.live.receive(state(snapshot.copy(playing = true, rev = 3)))
        assertEquals(3, rig.live.room.value?.rev)
        assertEquals(true, rig.live.room.value?.playing)
        rig.fire(RoomLive.PREDICT_TTL_MS)
        assertEquals(true, rig.live.room.value?.playing)
    }

    @Test
    fun foreignSnapshotWithoutOurOperationsReplacesRoom() = runTest {
        val rig = joined(room(members = listOf("ann")))
        val snapshot = assertNotNull(rig.live.room.value).let { it.copy(members = it.members + RoomMember("bob"), rev = 2) }
        rig.live.receive(state(snapshot))
        assertEquals(3, rig.live.room.value?.members?.size)
    }

    @Test
    fun staleSnapshotDoesNotTouchRoomOrPrediction() = runTest {
        val rig = joined()
        val base = assertNotNull(rig.live.room.value)
        rig.live.op(RoomOp.Play())
        rig.live.receive(state(base.copy(queue = emptyList()))) // тот же rev — повтор, не новее
        assertEquals(2, rig.live.room.value?.queue?.size)
        assertEquals(true, rig.live.room.value?.playing)
    }

    @Test
    fun snapshotOfOtherRoomIsIgnored() = runTest {
        val rig = joined()
        rig.live.receive(state(room().copy(id = "zzz", rev = 9)))
        assertEquals("r1", rig.live.room.value?.id)
    }

    @Test
    fun resyncNowGoesToFollowerOnlyInsideRoom() = runTest {
        val rig = joined()
        rig.live.resyncNow()
        assertEquals(1, rig.follower.resyncs)
        rig.live.receive("""{"type":"room.error","room":"r1","code":"not_member"}""")
        rig.live.resyncNow()
        assertEquals(1, rig.follower.resyncs)
    }

    @Test
    fun guestRemainsUntilConfirmedAndCanRetryAfterRefusal() = runTest {
        val source = room(host = "ann", members = listOf("host"), playing = true)
        val rig = joined(source)
        rig.live.op(RoomOp.Leave)
        rig.live.op(RoomOp.Leave)
        settle()
        assertEquals(source, rig.live.room.value)
        assertEquals(1, rig.sentTypes.count { it == "room.leave" })
        rig.live.receive("""{"type":"room.error","room":"r1","code":"forbidden"}""")
        assertEquals(source, rig.live.room.value)
        rig.live.op(RoomOp.Leave)
        settle()
        assertEquals(2, rig.sentTypes.count { it == "room.leave" })
        rig.live.receive(state(source.copy(members = source.members.take(1), rev = 2)))
        assertNull(rig.live.room.value)
    }

    @Test
    fun hostCloseWaitsForServerBeforeStoppingPlayback() = runTest {
        val source = room(playing = true)
        val rig = joined(source)
        val stops = rig.follower.stops
        rig.live.op(RoomOp.Close)
        settle()
        assertEquals(source, rig.live.room.value)
        assertEquals(stops, rig.follower.stops)
        rig.live.receive(state(source.copy(closed = true, playing = false, rev = 2)))
        assertNull(rig.live.room.value)
        assertEquals(stops + 1, rig.follower.stops)
    }

    @Test
    fun guestTimeoutKeepsPersonalPauseAndRetryUntilValidSnapshot() = runTest {
        val source = room(host = "ann", members = listOf("host"), playing = true)
        val rig = joined(source)
        var returns = 0
        rig.live.finishHook = { returns++ }
        rig.live.transport("r1", RoomCommand.Toggle, RoomControl.Player)
        rig.live.op(RoomOp.Leave)
        settle()
        rig.live.receive(state(source.copy(members = emptyList(), rev = 3)))
        rig.fire(RoomLive.PREDICT_TTL_MS)
        settle()
        assertTrue(rig.live.localPaused.value)
        assertFalse(rig.live.closing.value)
        assertEquals(0, returns)
        rig.live.op(RoomOp.Leave)
        settle()
        rig.live.receive(state(source.copy(rev = 2, closed = true)))
        rig.live.receive(state(source.copy(rev = 3)))
        assertEquals(1, returns)
        assertNull(rig.live.room.value)
    }

    @Test
    fun reconnectOnlyEndsConfirmedRoomAfterSuccessfulList() = runTest {
        val rig = joined()
        var returns = 0
        rig.live.finishHook = { returns++ }
        rig.rooms = emptyList()
        rig.listError = IOException()
        rig.live.load()
        assertEquals(0, returns)
        assertNotNull(rig.live.room.value)
        rig.listError = null
        rig.live.load()
        assertEquals(1, returns)
        assertNull(rig.live.room.value)
    }

    @Test
    fun rapidQueueChangesUseTheRevisionOfTheVisibleRows() = runTest {
        val rig = joined(room(queue = listOf("a", "b", "c", "d", "e"), rev = 9))
        val first = assertNotNull(rig.live.room.value)
        rig.live.queueRowOp(first, RoomOp.QueueRemove(1))
        rig.live.queueRowOp(first, RoomOp.QueueRemove(1)) // старый кадр
        rig.live.queueRowOp(assertNotNull(rig.live.room.value), RoomOp.QueueRemove(1))
        rig.live.queueRowOp(assertNotNull(rig.live.room.value), RoomOp.QueueMove(2, 1))
        settle()
        assertEquals(listOf(9, 10, 11), rig.sent.drop(1).map { obj(it)["client_rev"]!!.jsonPrimitive.int })
        assertEquals(listOf("a", "e", "d"), rig.live.room.value?.queue?.map { it.ref })
    }

    @Test
    fun emptyListStartedBeforeSocketConfirmationCannotEvictGuest() = runTest {
        val rig = Rig(backgroundScope)
        rig.live.load()
        rig.live.accept("r1")
        val joined = room(host = "ann", members = listOf("host"))
        rig.onList = { rig.live.receive(state(joined)) }
        rig.live.load()
        assertEquals(joined, rig.live.room.value)
        rig.onList = { rig.live.receive(state(joined.copy(rev = 2))) }
        rig.live.load()
        assertEquals(2, rig.live.room.value?.rev)
    }

    private suspend fun Rig.enableRemove() {
        onAccess = { _, _ -> RoomAccess(1, false, false, true) }
        assertEquals(true, live.access("r1", live.session)?.canRemove)
        assertTrue(live.canRemove.value)
    }

    @Test
    fun removeRequiresServerCapabilityAndMatchingVisitMemberAndRevision() = runTest {
        val rig = joined(room(members = listOf("ann"), rev = 8))
        val live = rig.live
        val old = SonarJson.decodeFromString(RoomAccess.serializer(),
            """{"version":0,"paused":false,"password_required":false}""")
        assertFalse(old.canRemove)
        val enabled = SonarJson.decodeFromString(RoomAccess.serializer(),
            """{"version":0,"paused":false,"password_required":false,"can_remove":true}""")
        assertTrue(enabled.canRemove)
        var calls = 0
        rig.onRemove = { id, username, rev ->
            calls++
            assertEquals("r1", id)
            assertEquals(obj("""{"username":"ann","rev":8}"""), RoomRest.removeBody(username, rev))
            room(rev = 9)
        }
        rig.onAccess = { _, _ -> old }
        live.access("r1", live.session)
        live.removeMember("r1", "ann", 8, live.session)
        settle()
        assertEquals(0, calls)
        rig.enableRemove()
        live.removeMember("r1", "host", 8, live.session)
        live.removeMember("r1", "other", 8, live.session)
        live.removeMember("r1", "ann", 7, live.session)
        live.removeMember("r1", "ann", 8, live.session - 1)
        live.removeMember("r2", "ann", 8, live.session)
        settle()
        assertEquals(0, calls)
        repeat(2) { live.removeMember("r1", "ann", 8, live.session) }
        assertTrue(live.removing.value)
        assertTrue(live.room.value!!.isMember("ann"))
        settle()
        assertEquals(1, calls)
        assertFalse(live.removing.value)
        assertEquals(room(rev = 9), live.room.value)
        live.receive(state(room(members = listOf("ann"), rev = 8)))
        assertFalse(live.room.value!!.isMember("ann"))
    }

    @Test
    fun removeConflictRefreshesWithoutRetryOrClosingHost() = runTest {
        for (code in listOf("stale", "not_member", "not_found")) {
            val rig = joined(room(members = listOf("ann")))
            rig.enableRemove()
            val changed = room(members = listOf("tom"), rev = 2)
            rig.rooms = listOf(changed)
            val loads = rig.listCalls
            var calls = 0
            rig.onRemove = { _, _, _ -> calls++; throw ApiError(if (code == "not_found") 404 else 409, code, "") }
            rig.live.removeMember("r1", "ann", 1, rig.live.session)
            settle()
            assertEquals(1, calls)
            assertEquals(loads + 1, rig.listCalls)
            assertEquals(changed, rig.live.room.value)
            if (code == "not_member") assertEquals(RoomLive.roomErrorText("no_user"), rig.said.last())
            assertEquals(code != "not_found", rig.live.canRemove.value)
            assertFalse(rig.live.removing.value)
        }
    }

    @Test
    fun removeCannotReplaceNewerSnapshotOrCrossAccounts() = runTest {
        val initial = room(members = listOf("ann"))
        val rig = joined(initial)
        rig.enableRemove()
        val advanced = initial.copy(rev = 3)
        rig.onRemove = { _, _, _ ->
            rig.live.receive(state(advanced))
            room(rev = 2)
        }
        rig.live.removeMember("r1", "ann", 1, rig.live.session)
        settle()
        assertEquals(advanced, rig.live.room.value)
        rig.onRemove = { _, _, _ ->
            rig.generation++
            rig.live.syncUsable()
            room(rev = 4)
        }
        rig.live.removeMember("r1", "ann", 3, rig.live.session)
        settle()
        assertNull(rig.live.room.value)
        assertFalse(rig.live.canRemove.value)
        assertFalse(rig.live.removing.value)
    }

    @Test
    fun removedGuestStopsAndLeavesOnlyOnNewCompleteSnapshot() = runTest {
        val initial = room(host = "ann", members = listOf("host"), playing = true, rev = 4)
        val rig = joined(initial)
        val live = rig.live
        val stops = rig.follower.stops
        var finishes = 0
        live.finishHook = { finishes++ }
        assertNull(live.access("r1", live.session))
        live.removeMember("r1", "ann", 4, live.session)
        assertFalse(live.removing.value)
        val removed = initial.copy(members = listOf(RoomMember("ann")), rev = 5)
        live.receive(state(removed.copy(rev = 4)))
        live.receive(state(removed.copy(members = emptyList())))
        assertEquals(initial, live.room.value)
        assertEquals(0, finishes)
        live.receive(state(removed))
        live.receive(state(removed))
        assertNull(live.room.value)
        assertTrue(rig.follower.stops > stops)
        assertFalse(rig.keep.last())
        assertEquals(1, finishes)
        assertEquals(RoomLive.roomErrorText("not_member"), rig.said.last())
    }

    // --- not_member, закрытие, выход из аккаунта

    @Test
    fun finalSnapshotShowsSelectionOnlyForConfirmedExitOrClosure() = runTest {
        for (mode in listOf("removed", "leave", "closed", "error")) {
            val rig = Rig(backgroundScope)
            val live = rig.live
            val selection = RoomSelection({ RoomSelectionOwner("host", 1, 0, 0, "test") },
                { emptySet() }, { emptyList() }) { _, _, _ -> false }
            live.selection = selection
            val start = room(host = "ann", members = listOf("host"))
            rig.rooms = listOf(start)
            rig.tracks["sc:1"] = makeTrack("sc:1", "A")
            live.load()
            settle()
            if (mode == "leave" || mode == "error") live.op(RoomOp.Leave)
            settle()
            var left = false
            live.finishHook = { left = true }
            when (mode) {
                "closed" -> live.receive(state(start.copy(rev = 2, closed = true)))
                "error" -> live.receive("""{"type":"room.error","room":"r1","code":"not_member"}""")
                else -> live.receive(state(start.copy(rev = 2, members = listOf(RoomMember("ann")))))
            }
            assertTrue(left)
            assertNull(live.room.value)
            if (mode == "leave" || mode == "closed") {
                assertEquals(listOf("sc:1"), selection.preview.value?.tracks?.map { it.ref })
            } else assertNull(selection.preview.value)
            rig.usable = false
            live.syncUsable()
            assertNull(selection.preview.value)
        }
    }

    @Test
    fun notMemberForgetsRoomAndStopsPlayer() = runTest {
        val rig = joined()
        val stops = rig.follower.stops
        rig.live.receive("""{"type":"room.error","room":"r1","code":"not_member"}""")
        assertNull(rig.live.room.value)
        assertTrue(rig.follower.stops > stops)
        assertEquals(RoomLive.roomErrorText("not_member"), rig.said.last())
    }

    @Test
    fun closedSnapshotRemovesRoomAndStopsPlayer() = runTest {
        val rig = joined()
        val closed = assertNotNull(rig.live.room.value).copy(closed = true, rev = 2)
        val stops = rig.follower.stops
        rig.live.receive(state(closed))
        assertNull(rig.live.room.value)
        assertTrue(rig.follower.stops > stops)
    }

    @Test
    fun lostSignInForgetsRoom() = runTest {
        val rig = joined()
        rig.usable = false
        rig.live.syncUsable()
        assertNull(rig.live.room.value)
        assertEquals(false, rig.keep.last())
    }

    @Test
    fun accountChangedDuringLimitsCannotPublishLimitsOrRequestRooms() = runTest {
        val rig = Rig(backgroundScope)
        rig.onLimits = { delay(1); rig.me = "next"; rig.generation++ }
        rig.live.load()
        assertEquals(0, rig.listCalls)
        assertEquals(RoomLimit.standard, rig.live.limit.value)
        assertFalse(rig.live.loaded.value)
    }

    @Test
    fun returningToSameAccountDuringListCannotReceiveOldInvitesOrJoin() = runTest {
        val rig = Rig(backgroundScope)
        rig.rooms = listOf(room())
        rig.invites = listOf(RoomInvite("old", "ann"))
        rig.onList = {
            rig.me = "other"
            rig.generation++
            delay(1)
            rig.me = "host"
            rig.generation++
        }
        rig.live.load()
        settle()
        assertNull(rig.live.room.value)
        assertTrue(rig.live.invites.value.isEmpty())
        assertTrue(rig.follower.followed.isEmpty())
        assertTrue(rig.sentTypes.isEmpty())
        assertFalse(rig.live.loaded.value)
    }

    @Test
    fun listStartedBeforeLeaveOrBeforeItsAcknowledgementCannotReopenRoom() = runTest {
        for (alreadyLeaving in listOf(false, true)) {
            val rig = joined()
            rig.invites = listOf(RoomInvite("old", "ann"))
            if (alreadyLeaving) rig.live.leave()
            rig.onList = {
                if (!alreadyLeaving) rig.live.leave()
                delay(1)
                rig.live.receive("""{"type":"room.error","room":"r1","code":"not_member"}""")
            }
            rig.live.load()
            settle()
            assertNull(rig.live.room.value)
            assertTrue(rig.live.invites.value.isEmpty())
            assertEquals(1, rig.follower.followed.size)
            assertEquals(1, rig.sentTypes.count { it == "room.join" })
        }
    }

    @Test
    fun staleCreateAndDelayedJoinCannotStartAnotherSession() = runTest {
        val rig = Rig(backgroundScope)
        rig.created = room()
        rig.createDelayMs = 50
        val job = launch { assertFalse(rig.live.create()) }
        settle()
        rig.generation += 2
        job.join()
        assertNull(rig.live.room.value)
        assertTrue(rig.sentTypes.isEmpty())
        rig.rooms = listOf(room())
        rig.live.load()
        rig.generation += 2
        settle()
        assertTrue(rig.sentTypes.isEmpty())
    }

    @Test
    fun otherAccountDoesNotInheritRoom() = runTest {
        val rig = joined()
        rig.me = "ann"
        rig.rooms = emptyList()
        rig.live.load()
        assertNull(rig.live.room.value)
    }

    // --- вход по приглашению

    @Test
    fun acceptJoinsAndWaitsForSnapshot() = runTest {
        val rig = Rig(backgroundScope)
        rig.me = "ann"
        rig.live.load() // как в приложении: экран сначала опрашивает комнаты
        rig.live.accept("r1")
        assertEquals(listOf("room.join"), rig.sentTypes)
        assertNull(rig.live.room.value)
        rig.live.receive(state(room(members = listOf("ann"))))
        assertEquals("r1", rig.live.room.value?.id)
        assertTrue(rig.liveTimers.all { it.ms != RoomLive.JOIN_TTL_MS }) // таймер входа снят
    }

    @Test
    fun joinTimeoutGivesUpAndIgnoresLateSnapshot() = runTest {
        val rig = Rig(backgroundScope)
        rig.me = "ann"
        rig.live.load()
        rig.live.accept("r1")
        rig.fire(RoomLive.JOIN_TTL_MS)
        assertEquals(RoomLive.roomErrorText("timeout"), rig.said.last())
        rig.live.receive(state(room(members = listOf("ann"))))
        assertNull(rig.live.room.value)
    }

    @Test
    fun incompatibleJoinKeepsTheInvitation() = runTest {
        val rig = Rig(backgroundScope)
        rig.invites = listOf(RoomInvite("r1", "ann"))
        rig.live.load()
        rig.live.accept("r1")
        rig.live.receive("""{"type":"room.error","room":"r1","code":"incompatible"}""")
        assertEquals(rig.invites, rig.live.invites.value)
        assertEquals(RoomLive.roomErrorText("incompatible"), rig.said.last())
    }

    @Test
    fun passwordIsRetriedOnceAndOnlyAcceptedRoomIsOpened() = runTest {
        val rig = Rig(backgroundScope)
        rig.invites = listOf(RoomInvite("r1", "ann"))
        rig.live.load()
        rig.live.accept("r1")
        rig.live.receive("""{"type":"room.error","room":"r1","code":"password_required"}""")
        assertEquals("r1", rig.live.entryId.value)
        var calls = 0
        rig.onEnter = { _, password ->
            calls++
            if (password != " correct ") throw ApiError(403, "wrong_password", "do-not-echo")
            room(host = "ann", members = listOf("host"))
        }
        rig.live.enterWithPassword("r1", "do-not-echo")
        rig.live.enterWithPassword("r1", " correct ")
        settle()
        assertEquals(1, calls)
        assertFalse(rig.said.last().contains("do-not-echo"))
        assertEquals(rig.invites, rig.live.invites.value)
        rig.live.enterWithPassword("r1", " correct ")
        settle()
        assertEquals(2, calls)
        assertEquals("r1", rig.live.room.value?.id)
        assertNull(rig.live.entryId.value)
        assertTrue(rig.live.invites.value.isEmpty())
        assertFalse(rig.sent.any { "correct" in it })
        assertEquals(2, rig.sentTypes.count { it == "room.join" })
        assertNull(rig.live.access("r1", rig.live.session))
    }

    @Test
    fun staleEntryAndAccessCannotAffectAnotherSession() = runTest {
        val rig = joined()
        val session = rig.live.session
        val rules = RoomAccess(7, false, true)
        rig.onAccess = { id, body ->
            assertEquals("r1", id)
            if (body != null) rig.live.receive(state(room(rev = 2).copy(closed = true)))
            rules
        }
        assertEquals(rules, rig.live.access("r1", session))
        assertNull(rig.live.access("r1", session, rules.pause(true)))
        rig.live.accept("r2")
        rig.live.receive("""{"type":"room.error","room":"r2","code":"password_required"}""")
        rig.onEnter = { _, _ ->
            rig.generation++
            rig.live.syncUsable()
            room().copy(id = "r2")
        }
        rig.live.enterWithPassword("r2", "test")
        settle()
        assertNull(rig.live.room.value)
        assertNull(rig.live.entryId.value)
    }

    @Test
    fun passwordAndPausedEntryKeepOneInvitationForRetry() = runTest {
        val rig = Rig(backgroundScope)
        rig.invites = listOf(RoomInvite("r1", "ann"))
        rig.live.load()
        for (code in listOf("password_required", "entry_paused")) {
            rig.live.accept("r1")
            val error = """{"type":"room.error","room":"r1","code":"$code"}"""
            rig.live.receive(error)
            rig.live.receive(error)
            assertEquals(rig.invites, rig.live.invites.value)
            assertNull(rig.live.room.value)
            val expected = RoomLive.roomErrorText(code)
            assertEquals(expected, RoomLive.failText(ApiError(403, code, "x")))
            if (code == "password_required") {
                assertEquals("r1", rig.live.entryId.value)
                assertTrue(rig.said.isEmpty()) // диалог уже объясняет причину
                rig.live.cancelEntry()
                assertNull(rig.live.entryId.value)
                assertEquals(rig.invites, rig.live.invites.value)
            } else {
                assertNull(rig.live.entryId.value)
                assertEquals(listOf(expected), rig.said)
            }
        }
        rig.live.accept("r1")
        rig.live.receive(state(room(host = "ann", members = listOf("host"))))
        assertTrue(rig.live.invites.value.isEmpty())
        assertEquals("r1", rig.live.room.value?.id)
    }

    @Test
    fun joinRefusedShowsReasonAndNoRoom() = runTest {
        val rig = Rig(backgroundScope)
        rig.me = "ann"
        rig.live.load()
        rig.live.accept("r1")
        rig.live.receive("""{"type":"room.error","room":"r1","code":"full"}""")
        assertNull(rig.live.room.value)
        assertEquals(RoomLive.roomErrorText("full"), rig.said.last())
    }

    @Test
    fun acceptRefusedWhileMyOwnRoomIsOpen() = runTest {
        val rig = joined()
        rig.live.accept("other")
        assertEquals("r1", rig.live.room.value?.id)
        assertEquals(listOf("room.join"), rig.sentTypes) // второго join нет
    }

    @Test
    fun socialChangeWithoutStateLeavesRoomAndDropsLateInvites() = runTest {
        val rig = Rig(backgroundScope)
        rig.me = "guest"
        rig.rooms = listOf(room(members = listOf("guest"), playing = true))
        rig.live.load()
        rig.live.receive("""{"type":"room.invite","room_id":"r7","from":"third"}""")
        val old = rig.saidActions.last().single()
        val before = rig.follower.stops
        val delayed = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.onList = { delayed.await() }
        rig.invites = listOf(RoomInvite("r7", "third"))
        backgroundScope.launch { rig.live.load() }
        settle()
        rig.onList = {}
        rig.rooms = emptyList()
        rig.invites = emptyList()
        rig.live.contactChanged("host")
        assertTrue(rig.live.invites.value.isEmpty())
        old.run()
        settle()
        delayed.complete(Unit)
        settle()
        assertNull(rig.live.room.value)
        assertTrue(rig.live.invites.value.isEmpty())
        assertTrue(rig.follower.stops > before)
        assertFalse(rig.sent.any { it.contains("r7") })
    }

    @Test
    fun contactChangeDropsJoinInFlightAndLateCreationSnapshot() = runTest {
        val guest = Rig(backgroundScope).apply { me = "guest" }
        guest.live.accept("r1")
        guest.live.contactChanged("host")
        guest.live.onState(room(members = listOf("guest")))
        settle()
        assertNull(guest.live.room.value)

        val host = Rig(backgroundScope)
        host.created = room(members = listOf("guest"))
        host.createDelayMs = 100
        host.live.createRoom()
        settle()
        host.live.contactChanged("guest")
        settle()
        host.rooms = listOf(room(rev = 2))
        advanceTimeBy(101)
        settle()
        assertEquals(listOf("host"), host.live.room.value?.members?.map { it.username })
        assertEquals(2, host.live.room.value?.rev)
        assertFalse(host.live.busy.value)
    }

    @Test
    fun socialChangeWithoutStateKeepsHostAndReloadsMembers() = runTest {
        val rig = joined(room(members = listOf("guest", "other")))
        rig.rooms = listOf(room(members = listOf("other"), rev = 2))
        rig.live.contactChanged("guest")
        settle()
        assertEquals(listOf("host", "other"), rig.live.room.value?.members?.map { it.username })
        assertEquals(2, rig.live.room.value?.rev)
    }

    @Test
    fun inviteEventAddsCardAndDeclineHidesIt() = runTest {
        val rig = Rig(backgroundScope)
        rig.me = "ann"
        rig.live.receive("""{"type":"room.invite","room_id":"r7","from":"host"}""")
        assertEquals(listOf(RoomInvite("r7", "host")), rig.live.invites.value)
        rig.live.receive("""{"type":"room.invite","room_id":"r7","from":"host"}""")
        assertEquals(1, rig.live.invites.value.size)
        rig.live.decline("r7")
        assertTrue(rig.live.invites.value.isEmpty())
        rig.invites = listOf(RoomInvite("r7", "host"))
        rig.live.load()
        assertTrue(rig.live.invites.value.isEmpty()) // отказанное не возвращается опросом
    }

    // --- выход

    @Test
    fun leaveIsRepeatedAfterReconnectUntilConfirmed() = runTest {
        val rig = joined(room(members = listOf("ann")))
        rig.live.leave()
        settle()
        assertNull(rig.live.room.value)
        assertEquals(1, rig.sentTypes.count { it == "room.leave" })
        // связь оборвалась и вернулась, а выход не подтверждён — шлём ещё раз
        rig.live.onConnected()
        settle()
        assertEquals(2, rig.sentTypes.count { it == "room.leave" })
        // сервер прислал снимок без меня — выход подтверждён
        val after = room(members = listOf("ann")).let { it.copy(members = it.members.filter { m -> m.username != "host" }, rev = 2) }
        rig.live.receive(state(after))
        rig.rooms = emptyList()
        rig.live.onConnected()
        settle()
        assertEquals(2, rig.sentTypes.count { it == "room.leave" })
        assertNull(rig.live.room.value)
    }

    @Test
    fun leaveConfirmedByNotMemberError() = runTest {
        val rig = joined()
        rig.live.leave()
        settle()
        rig.live.receive("""{"type":"room.error","room":"r1","code":"not_member"}""")
        rig.rooms = emptyList()
        rig.live.onConnected()
        settle()
        assertEquals(1, rig.sentTypes.count { it == "room.leave" })
    }

    @Test
    fun stateOfRoomWeAreLeavingDoesNotBringItBack() = runTest {
        val rig = joined()
        rig.live.leave()
        settle()
        rig.live.receive(state(room(rev = 5))) // опоздавший снимок, где я ещё участник
        assertNull(rig.live.room.value)
    }

    // --- автопереход

    @Test
    fun onlyLeaderAdvancesWhenTrackEnds() = runTest {
        val rig = Rig(backgroundScope)
        rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = 200_000)
        rig.tracks["sc:2"] = makeTrack("sc:2", "B")
        rig.localNow = 191_000
        rig.rooms = listOf(room(playing = true)) // якорь: 1000 мс, позиция 0 — к 191 000 играет 190 с из 200 с
        rig.live.load()
        settle()
        val waits = rig.liveTimers.map { it.ms }.filter { it != RoomLive.PREDICT_TTL_MS }
        assertEquals(listOf(10_000L), waits)
        rig.fire(10_000)
        settle()
        assertEquals(listOf("next"), rig.sentOps)
        assertEquals(1, rig.live.room.value?.pos)
    }

    @Test
    fun listenerNeverAdvances() = runTest {
        val rig = Rig(backgroundScope)
        rig.me = "ann"
        rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = 200_000)
        rig.localNow = 191_000
        rig.rooms = listOf(room(members = listOf("ann"), playing = true))
        rig.live.load()
        settle()
        assertTrue(rig.liveTimers.isEmpty())
        assertEquals(emptyList(), rig.sentOps)
    }

    @Test
    fun advanceIsSentOncePerSnapshot() = runTest {
        val rig = Rig(backgroundScope)
        rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = 200_000)
        rig.localNow = 191_000
        rig.rooms = listOf(room(playing = true))
        rig.live.load()
        settle()
        rig.fire(10_000)
        settle()
        rig.fire(RoomLive.PREDICT_TTL_MS) // сервер молчит — откат на тот же снимок
        settle()
        assertEquals(0, rig.live.room.value?.pos)
        assertTrue(rig.liveTimers.isEmpty(), "на тот же rev и трек второй `next` не планируем")
        assertEquals(listOf("next"), rig.sentOps)
    }

    @Test
    fun lastTrackDoesNotScheduleAdvance() = runTest {
        val rig = Rig(backgroundScope)
        rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = 200_000)
        rig.localNow = 191_000
        rig.rooms = listOf(room(queue = listOf("sc:1"), playing = true))
        rig.live.load()
        settle()
        assertTrue(rig.liveTimers.isEmpty())
    }

    // --- предложения, часы, прочее

    @Test
    fun revokingQueueEditForgetsSuggestionsAndRejectsOldRowActions() = runTest {
        val base = room(host = "ann", members = listOf("host"))
        val active = base.copy(members = base.members.map { it.copy(queueEditor = it.username == "host") })
        val rig = joined(active)
        val live = rig.live
        val suggestion = """{"type":"room.suggested","room":"r1","by":"tom","ref":"sc:5"}"""
        live.receive(suggestion)
        assertEquals(1, live.suggestions.value.size)
        live.receive(state(active.copy(rev = 2, members = active.members.map { it.copy(queueEditor = false) })))
        live.receive(suggestion)
        assertTrue(live.suggestions.value.isEmpty())
        val sent = rig.sent.size
        live.queueRowOp(active, RoomOp.QueueMove(1, 0))
        live.queueRowOp(active, RoomOp.QueueAdd("sc:1"))
        live.queueRowOp(active, RoomOp.QueueVote("q1", true))
        settle()
        assertEquals(sent, rig.sent.size)
        val current = assertNotNull(live.room.value)
        live.queueRowOp(current, RoomOp.QueueVote("q1", true))
        settle()
        assertEquals(RoomWire.opMessage("r1", RoomOp.QueueVote("q1", true), 2), rig.sent.last())
    }

    @Test
    fun suggestionsAreDedupedAndLimitedToMyRoom() = runTest {
        val rig = joined()
        val json = """{"type":"room.suggested","room":"r1","by":"ann","ref":"sc:5"}"""
        rig.live.receive(json)
        rig.live.receive(json)
        rig.live.receive("""{"type":"room.suggested","room":"zzz","by":"ann","ref":"sc:6"}""")
        assertEquals(listOf(RoomSuggestion("ann", "sc:5")), rig.live.suggestions.value)
        rig.live.resolveSuggestion(RoomSuggestion("ann", "sc:5"), toQueue = true)
        assertTrue(rig.live.suggestions.value.isEmpty())
        assertEquals("sc:5", rig.live.room.value?.queue?.last()?.ref)
    }

    @Test
    fun pongsGiveServerClock() = runTest {
        val rig = Rig(backgroundScope)
        rig.localNow = 1100 // пинг ушёл в 1000, ответ пришёл в 1100: сервер ответил посередине, на 1050
        rig.live.receive("""{"type":"pong","t0":1000,"server_ts":6050}""")
        assertEquals(ClockEstimate(offset = 5000, rtt = 100), rig.live.clock.value)
        assertEquals(6100L, rig.live.now())
    }

    @Test
    fun createOpensRoomAndReportsRefusal() = runTest {
        val rig = Rig(backgroundScope)
        assertFalse(rig.live.create())
        assertEquals(RoomLive.roomErrorText("already_open"), rig.said.last())
        rig.created = room()
        assertTrue(rig.live.create())
        settle()
        assertEquals("r1", rig.live.room.value?.id)
        assertEquals(listOf("room.join"), rig.sentTypes)
        assertFalse(rig.live.busy.value)
    }

    @Test
    fun retryReusesRequestAndAnchorAndOpensTheRoomOnlyAfterConfirmation() = runTest {
        val rig = Rig(backgroundScope)
        val tracks = List(255) { makeTrack("sc:1", "track") }
        val player = PlaybackState(current = tracks[36], queue = tracks, pos = 36)
        val origin = RoomSeedOrigin.of(1, RoomGeneration(0, 0), player)
        val preview = RoomSeedPreview(origin, player)
        rig.created = room(queue = tracks.map { it.ref }).copy(pos = 36, anchor = RoomAnchor(0, 31_000))
        var parts = 0
        rig.onPart = { rig.failAfterPart = ++parts == 2 }
        assertFalse(rig.live.createFromQueue(preview.prepare(RoomSeedChoice.All, 31_000, true)) { origin })
        assertEquals(31_000L, rig.live.retryFor(preview, RoomSeedChoice.All, emptyList())?.positionMs)
        assertNull(rig.live.retryFor(preview, RoomSeedChoice.Current, emptyList()))
        assertNull(rig.live.retryFor(preview, RoomSeedChoice.All, listOf("another")))
        assertNull(rig.live.room.value)
        assertTrue(rig.follower.followed.isEmpty())
        assertTrue(rig.live.createFromQueue(preview.prepare(RoomSeedChoice.All, 44_000, true)) { origin })
        assertEquals(5, parts)
        assertEquals(rig.attempts.first().requestId, rig.attempts.last().requestId)
        assertEquals(31_000L, rig.attempts.last().positionMs)
        assertEquals(36, rig.follower.followed.single().pos)
    }

    @Test
    fun lostFinalReplyThenClosedRoomDropsRetryWithoutJoiningAndAllowsFreshCreation() = runTest {
        val rig = Rig(backgroundScope)
        val player = PlaybackState()
        val origin = RoomSeedOrigin.of(1, RoomGeneration(0, 0), player)
        val view = RoomSeedPreview(origin, player)
        fun prepare() = view.prepare(RoomSeedChoice.Empty, 0, false)
        val first = prepare()
        rig.onFinish = { throw IOException("lost response") }
        assertFalse(rig.live.createFromQueue(first) { origin })
        val retry = assertNotNull(rig.live.retryFor(view, RoomSeedChoice.Empty, emptyList()))
        assertEquals(first.requestId, retry.requestId)
        rig.onFinish = {}
        rig.created = room().copy(closed = true)
        var pending: RoomSeed? = retry
        assertFalse(rig.live.createFromQueue(retry, onClosed = { pending = null }) { origin })
        assertNull(pending)
        settle()
        assertEquals(RoomLive.roomErrorText("closed"), rig.said.last())
        assertNull(rig.live.retryFor(view, RoomSeedChoice.Empty, emptyList()))
        assertNull(rig.live.room.value)
        assertTrue(rig.sentTypes.isEmpty())
        assertTrue(rig.follower.followed.isEmpty())
        assertFalse(rig.live.busy.value)
        rig.created = room().copy(id = "fresh")
        assertTrue(rig.live.createFromQueue(prepare()) { origin })
        settle()
        assertTrue(first.requestId != rig.attempts.last().requestId)
        assertEquals("fresh", rig.live.room.value?.id)
        assertEquals(listOf("room.join"), rig.sentTypes)
    }

    @Test
    fun oldAccountOrNewOccurrenceOfSameTrackCannotTakeOverPlayback() = runTest {
        val tracks = List(255) { makeTrack("sc:1", "track") }
        val player = PlaybackState(current = tracks[36], queue = tracks, pos = 36)
        val original = RoomSeedOrigin.of(1, RoomGeneration(0, 0), player)
        val preview = RoomSeedPreview(original, player)
        for (changed in listOf(original.copy(owner = 3), original.copy(pos = 37), original.copy(timeline = 2))) {
            for (atFinish in listOf(false, true)) {
                val rig = Rig(backgroundScope)
                rig.created = room()
                var origin = original
                var parts = 0
                rig.onPart = { parts++; if (!atFinish) origin = changed }
                rig.onFinish = { origin = changed }
                assertFalse(rig.live.createFromQueue(preview.prepare(RoomSeedChoice.All, 31_000, true)) { origin })
                assertEquals(if (atFinish) 3 else 1, parts)
                assertNull(rig.live.room.value)
                assertTrue(rig.follower.followed.isEmpty())
                assertFalse(rig.live.busy.value)
            }
        }
    }

    @Test
    fun createRoomWrapperFinishesEvenIfCallerScopeIsCancelled() = runTest {
        val rig = Rig(backgroundScope)
        rig.created = room()
        rig.createDelayMs = 300 // POST /rooms ещё в пути
        val callerScope = CoroutineScope(coroutineContext + Job())
        callerScope.launch { rig.live.createRoom() }
        settle()
        assertTrue(rig.live.busy.value)
        callerScope.cancel() // карточка ушла из композиции, пока комната создавалась
        advanceTimeBy(400)
        settle()
        assertEquals("r1", rig.live.room.value?.id)
        assertEquals(listOf("room.join"), rig.sentTypes)
        assertFalse(rig.live.busy.value)
    }

    @Test
    fun newRoomCanBeCreatedAfterConfirmedClose() = runTest {
        val rig = joined()
        rig.live.receive(state(room(rev = 2).copy(closed = true)))
        assertNull(rig.live.room.value)
        rig.created = room(rev = 5)
        rig.live.createRoom()
        settle()
        assertEquals(false, rig.live.room.value?.closed)
        assertEquals(5, rig.live.room.value?.rev)
    }

    @Test
    fun acceptWrapperJoinsRoomInRoomScope() = runTest {
        val rig = Rig(backgroundScope)
        rig.live.acceptInvite("r7")
        settle()
        assertEquals(listOf("room.join"), rig.sentTypes)
    }

    @Test
    fun inviteWrapperTellsWhoWasInvited() = runTest {
        val rig = joined()
        rig.live.inviteFriend("ann", "Аня")
        settle()
        assertEquals("Аня позван в комнату", rig.said.last())
    }

    @Test
    fun closedRoomReleasesSocket() = runTest {
        val rig = joined()
        assertEquals(true, rig.keep.last())
        rig.live.receive(state(room(rev = 2).copy(closed = true)))
        assertNull(rig.live.room.value)
        assertEquals(false, rig.keep.last()) // но сокет ей больше не нужен
    }

    private suspend fun TestScope.watchedListCalls(socketOn: Boolean): Int {
        val rig = Rig(backgroundScope)
        rig.socketOn = socketOn
        val watcher = launch { rig.live.watch() }
        settle()
        advanceTimeBy(RoomLive.POLL_MS + 1)
        settle()
        watcher.cancel()
        watcher.join()
        return rig.listCalls
    }

    @Test
    fun watchPollsRestOnlyWithoutSocket() = runTest {
        assertEquals(1, watchedListCalls(socketOn = true)) // только первое чтение при открытии экрана
        assertTrue(watchedListCalls(socketOn = false) > 1)
    }

    @Test
    fun failedFirstLoadSetsLoadFailedUntilNextSuccess() = runTest {
        val rig = Rig(backgroundScope)
        rig.listError = ApiError.network("down")
        rig.live.load()
        assertTrue(rig.live.loadFailed.value)
        assertFalse(rig.live.loaded.value)
        rig.listError = null
        rig.live.load()
        assertFalse(rig.live.loadFailed.value)
        assertTrue(rig.live.loaded.value)
    }

    @Test
    fun watchRetriesFailedFirstLoadEvenWithSocket() = runTest {
        val rig = Rig(backgroundScope)
        rig.socketOn = true
        rig.listError = ApiError.network("down")
        val watcher = launch { rig.live.watch() }
        settle()
        assertEquals(1, rig.listCalls)
        advanceTimeBy(RoomLive.POLL_MS + 1)
        settle()
        assertEquals(2, rig.listCalls) // сокет жив, но список так и не загрузился — повторяем
        rig.listError = null
        advanceTimeBy(RoomLive.POLL_MS + 1)
        settle()
        assertEquals(3, rig.listCalls)
        assertTrue(rig.live.loaded.value)
        advanceTimeBy(RoomLive.POLL_MS + 1)
        settle()
        assertEquals(3, rig.listCalls) // загрузилось — снова только события сокета
        watcher.cancel()
        watcher.join()
    }

    @Test
    fun watchClosesScreenWhenCancelled() = runTest {
        val rig = Rig(backgroundScope)
        val watcher = launch { rig.live.watch() }
        settle()
        assertTrue(rig.live.screenIsOpen)
        watcher.cancel()
        watcher.join()
        assertFalse(rig.live.screenIsOpen)
    }

    @Test
    fun inviteToastEnterAcceptsAndOpensRoomsScreen() = runTest {
        val rig = Rig(backgroundScope)
        rig.me = "ann"
        var opened = 0
        rig.live.openHook = { opened += 1 }
        rig.live.receive("""{"type":"room.invite","room_id":"r7","from":"host"}""")
        val action = rig.saidActions.last().firstOrNull()
        assertNotNull(action)
        action.run()
        settle()
        assertEquals(1, opened)
        // экран комнат уже открыт — второй раз не открываем
        rig.live.screenOpened()
        action.run()
        settle()
        assertEquals(1, opened)
    }

    @Test
    fun socketIsKeptOnlyWhileScreenOrRoomExists() = runTest {
        val rig = Rig(backgroundScope)
        rig.live.screenOpened()
        assertEquals(true, rig.keep.last())
        rig.live.screenClosed()
        assertEquals(false, rig.keep.last())
        rig.rooms = listOf(room())
        rig.live.load()
        assertEquals(true, rig.keep.last())
    }

    @Test
    fun connectedSendsJoinAndFivePingsOverTime() = runTest {
        val rig = joined()
        rig.live.onConnected()
        advanceTimeBy(1001) // пинги — с паузой 250 мс
        settle()
        assertEquals(5, rig.sentTypes.count { it == "ping" })
        assertEquals(2, rig.sentTypes.count { it == "room.join" }) // при открытии комнаты и при подключении
    }

    // --- чистые функции

    @Test
    fun parseKnownEventsAndRejectGarbage() {
        assertEquals(RoomEvent.Pong(1, 2), RoomWire.parse("""{"type":"pong","t0":1,"server_ts":2}"""))
        assertEquals(RoomEvent.Error("r", "full"), RoomWire.parse("""{"type":"room.error","room":"r","code":"full"}"""))
        assertEquals(
            RoomEvent.Suggested("r", "a", "sc:1"),
            RoomWire.parse("""{"type":"room.suggested","room":"r","by":"a","ref":"sc:1"}"""),
        )
        assertEquals(RoomEvent.Invite("r", "a"), RoomWire.parse("""{"type":"room.invite","room_id":"r","from":"a"}"""))
        assertEquals(RoomEvent.State(room()), RoomWire.parse(state(room())))
        assertNull(RoomWire.parse("""{"type":"dm.message"}"""))
        assertNull(RoomWire.parse("""{"type":"pong","t0":1e30,"server_ts":2}""")) // не влезает в Long — не падаем
        assertNull(RoomWire.parse("""{"type":"pong","t0":"1","server_ts":2}"""))
        assertNull(RoomWire.parse("""{"type":"room.error","room":"r"}"""))
        assertNull(RoomWire.parse("""{"type":"room.state","room":{}}"""))
        assertNull(RoomWire.parse("не json"))
        assertNull(RoomWire.parse("[1]"))
    }

    @Test
    fun opMessageShape() {
        val pause = obj(RoomWire.opMessage("r1", RoomOp.Pause(1234), clientRev = 3))
        assertEquals("room.op", pause["type"]?.string)
        assertEquals("r1", pause["room"]?.string)
        assertEquals(3, pause["client_rev"]?.jsonPrimitive?.int)
        val op = pause["op"]?.jsonObject
        assertEquals("pause", op?.get("type")?.string)
        assertEquals(1234, op?.get("position_ms")?.jsonPrimitive?.int)

        val play = obj(RoomWire.opMessage("r1", RoomOp.Play(), clientRev = 1))["op"]?.jsonObject
        assertNull(play?.get("position_ms"))
        val dj = obj(RoomWire.opMessage("r1", RoomOp.DjSet("ann", true), clientRev = 1))["op"]?.jsonObject
        assertEquals("ann", dj?.get("username")?.string)
        assertEquals(true, (dj?.get("on") as? JsonPrimitive)?.boolean)
        val move = obj(RoomWire.opMessage("r1", RoomOp.QueueMove(2, 0), clientRev = 1))["op"]?.jsonObject
        val clear = obj(RoomWire.opMessage("r1", RoomOp.QueueClear, clientRev = 1))["op"]?.jsonObject
        assertEquals("""{"type":"queue.clear"}""", clear.toString())
        assertEquals("queue.move", move?.get("type")?.string)
        assertEquals(2, move?.get("from")?.jsonPrimitive?.int)
        assertEquals(0, move?.get("to")?.jsonPrimitive?.int)
        assertEquals("""{"room":"r1","transport_version":2,"type":"room.join"}""", RoomWire.join("r1"))
        assertEquals("""{"speed":1.25,"type":"speed.set"}""",
            obj(RoomWire.opMessage("r1", RoomOp.SpeedSet(1.25), 4))["op"].toString())
        assertEquals("""{"room":"r1","type":"room.leave"}""", RoomWire.leave("r1"))
        assertEquals("""{"ref":"sc:1","room":"r1","type":"room.suggest"}""", RoomWire.suggest("r1", "sc:1"))
        assertEquals("""{"t0":1000,"type":"ping"}""", RoomWire.ping(1000))
    }

    @Test
    fun pauseFromRoomSendsAnchorAtClickTimeForOlderServers() = runTest {
        for (duration in listOf(0, 60_000)) {
            val rig = Rig(backgroundScope)
            rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = duration)
            rig.rooms = listOf(room(playing = true).copy(speed = 1.25))
            rig.live.load()
            settle()
            rig.localNow = 101_000
            rig.live.transport("r1", RoomCommand.Toggle, RoomControl.Room)
            settle()
            val sent = obj(rig.sent.last())["op"]!!.jsonObject
            assertEquals(if (duration == 0) 125_000 else 60_000, sent["position_ms"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun fourHostPausesAcrossControlsSendOnceAndStaySilentAfterLostSendAndOldPlayingRevision() = runTest {
        val initial = room(playing = true, rev = 12)
        val rig = Rig(backgroundScope)
        rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = 10_000)
        rig.rooms = listOf(initial)
        val live = rig.live
        live.load()
        settle()
        rig.localNow += 9_999
        val attempts = mutableListOf<JsonObject>()
        rig.beforeSend = { message ->
            val request = obj(message)
            if (request["op"]?.jsonObject?.get("type")?.string == "pause") {
                attempts += request
                throw IOException("offline")
            }
        }
        val previous = rig.follower.followed.size
        for (control in listOf(RoomControl.Player, RoomControl.MediaSession, RoomControl.MediaSession, RoomControl.Room))
            live.transport("r1", RoomCommand.SetPlaying(false), control)
        settle()
        assertEquals(12, attempts.single()["client_rev"]!!.jsonPrimitive.int)
        assertEquals(9_999, attempts.single()["op"]!!.jsonObject["position_ms"]!!.jsonPrimitive.int)
        rig.fire(RoomLive.PREDICT_TTL_MS)
        settle()
        assertTrue(rig.sent.any { obj(it)["pause_check"]?.string != null })
        live.receive(state(initial))
        assertFalse(rig.follower.followed.drop(previous).any { it.playing })
        assertFalse(live.canPlay("room:r1", "sc:1"))
        assertTrue(live.awaitingConfirmation.value)
        live.receive(state(initial.copy(rev = 13, playing = false)))
        assertFalse(live.awaitingConfirmation.value)
        live.transport("r1", RoomCommand.SetPlaying(true), RoomControl.Player)
        settle()
        assertEquals(listOf("play"), rig.sentOps)
        assertEquals(1, attempts.size)
        assertEquals(true, live.room.value?.playing)
    }

    @Test
    fun fourGuestPausesAreLocalAndCannotFollowAnotherAccount() = runTest {
        val initial = room("other", members = listOf("host"), playing = true)
        val rig = joined(initial)
        val live = rig.live
        val session = live.session
        for (control in listOf(RoomControl.Player, RoomControl.MediaSession, RoomControl.MediaSession, RoomControl.Room))
            live.transport("r1", RoomCommand.SetPlaying(false), control)
        val next = initial.copy(rev = 2, pos = 1)
        repeat(2) { live.receive(state(next)) }
        settle()
        assertTrue(live.localPaused.value)
        assertEquals(1, rig.follower.pauses)
        assertTrue(rig.sentOps.isEmpty())
        assertFalse(live.canPlay("room:r1", "sc:2"))
        rig.generation++
        rig.rooms = emptyList()
        live.load()
        settle()
        assertFalse(live.localPaused.value)
        assertNull(live.room.value)
        assertTrue(live.tracks.value.isEmpty())
        live.receive(state(next.copy(rev = 3)))
        live.transport("r1", RoomCommand.SetPlaying(false), RoomControl.MediaSession, session)
        assertNull(live.room.value)
        assertTrue(rig.sentOps.isEmpty())
    }

    @Test
    fun hostPauseFromEachControlIsIdempotentAndWaitsForAnActualReply() = runTest {
        for (source in RoomControl.entries) {
            val initial = room(leader = "guest", members = listOf("guest"), playing = true)
            val rig = joined(initial)
            val live = rig.live
            repeat(2) { live.transport("r1", RoomCommand.SetPlaying(false), source) }
            settle()
            assertEquals(listOf("pause"), rig.sentOps)
            assertEquals(false, live.localPaused.value)
            assertEquals(false, rig.follower.followed.last().playing)
            rig.localNow += 30_000L
            rig.fire(RoomLive.PREDICT_TTL_MS)
            live.receive(state(initial))
            live.receive(state(initial.copy(rev = 2, pos = 1)))
            assertEquals(false, live.room.value?.playing)
            live.receive(state(initial.copy(rev = 3, pos = 1, playing = false)))
            assertFalse(live.awaitingConfirmation.value)
            live.transport("r1", RoomCommand.Toggle, source)
            settle()
            assertEquals(listOf("pause", "play"), rig.sentOps)
            assertEquals(CommandResult.Waiting, live.lastCommand?.result)
            assertEquals(source, live.lastCommand?.source)
            live.receive(state(initial.copy(rev = 4, pos = 1)))
            assertEquals(CommandResult.Confirmed, live.lastCommand?.result)
        }
    }

    @Test
    fun quickNavigationUsesDisplayedRevisionAndPreservesOrderWhenFirstSendSuspends() = runTest {
        val rig = joined(room(rev = 7))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.beforeSend = { if (obj(it)["op"]?.jsonObject?.get("type")?.string == "next") gate.await() }
        rig.live.op(RoomOp.Next)
        rig.live.op(RoomOp.Prev)
        rig.live.op(RoomOp.Seek(250))
        rig.live.op(RoomOp.Jump(1))
        settle()
        assertEquals(emptyList(), rig.sentOps)
        gate.complete(Unit)
        settle()
        assertEquals(listOf("next", "prev", "seek", "jump"), rig.sentOps)
        assertEquals(listOf(7, 8, 9, 10), rig.sent.drop(1).map { obj(it)["client_rev"]!!.jsonPrimitive.int })
    }

    @Test
    fun seekToEndWaitsForConfirmationBeforeSchedulingAdvance() = runTest {
        val rig = Rig(backgroundScope)
        rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = 10_000)
        rig.rooms = listOf(room(playing = true))
        rig.live.load()
        settle()
        val oldTimer = rig.liveTimers.single()
        rig.live.op(RoomOp.Seek(10_000))
        oldTimer.work()
        assertFalse(rig.liveTimers.any { it.ms == 0L })
        rig.fire(0)
        settle()
        assertEquals(listOf("seek"), rig.sentOps)
        rig.live.onState(assertNotNull(rig.live.room.value))
        rig.fire(0)
        settle()
        assertEquals(listOf("seek", "next"), rig.sentOps)
        assertEquals(2, obj(rig.sent.last())["client_rev"]!!.jsonPrimitive.int)
    }

    @Test
    fun missingPauseReplyChecksTheRoomOnTimeoutAndAgainOnReconnect() = runTest {
        val initial = room(playing = true, rev = 7)
        val rig = joined(initial)
        val live = rig.live
        live.transport("r1", RoomCommand.Toggle, RoomControl.Player)
        settle()
        rig.fire(RoomLive.PREDICT_TTL_MS)
        settle()
        assertEquals("room.join", rig.sentTypes.last())
        val first = assertNotNull(obj(rig.sent.last())["pause_check"]?.string)
        assertTrue(first.matches(Regex("[a-zA-Z0-9-]{1,64}")))
        live.receive(state(initial))
        live.onConnected()
        settle()
        val key = assertNotNull(rig.sent.mapNotNull { obj(it)["pause_check"]?.string }.lastOrNull())
        assertTrue(first != key)
        live.receive(checked(initial, first)) // запоздалый ответ первого запроса
        live.receive(checked(initial.copy(rev = 6), key))
        live.receive(state(initial)) // обычный повтор
        assertEquals(false, live.room.value?.playing)
        live.receive(checked(initial, key))
        assertEquals(initial, live.room.value)
        assertFalse(live.awaitingConfirmation.value)
        assertEquals(CommandResult.Rejected, live.lastCommand?.result)
        assertTrue(rig.said.isNotEmpty())
        assertEquals(listOf("pause"), rig.sentOps)
    }

    @Test
    fun failedPauseSendAndLostFirstCheckStaySilentUntilServerConfirmsThePause() = runTest {
        val initial = room(playing = true, rev = 7)
        val rig = joined(initial)
        val live = rig.live
        rig.sendError = IOException("offline")
        live.transport("r1", RoomCommand.Toggle, RoomControl.MiniPlayer)
        settle()
        assertEquals(false, live.room.value?.playing)
        rig.fire(RoomLive.PREDICT_TTL_MS)
        settle()
        assertEquals(false, live.room.value?.playing)
        rig.sendError = null
        rig.fire(RoomLive.JOIN_TTL_MS)
        settle()
        val key = assertNotNull(obj(rig.sent.last())["pause_check"]?.string)
        val paused = initial.copy(rev = 8, playing = false)
        live.receive(checked(paused, key))
        assertEquals(paused, live.room.value)
        assertEquals(CommandResult.Confirmed, live.lastCommand?.result)
        assertFalse(live.awaitingConfirmation.value)
        assertTrue(rig.liveTimers.isEmpty())
        assertTrue(rig.sentOps.isEmpty())
    }

    @Test
    fun checkedSnapshotCannotUndoManualPlayConfirmationOrNewVisit() = runTest {
        for (finish in listOf("play", "ack", "leave")) {
            val initial = room(playing = true)
            val rig = joined(initial)
            val live = rig.live
            live.transport("r1", RoomCommand.Toggle, RoomControl.Room)
            settle()
            rig.fire(RoomLive.PREDICT_TTL_MS)
            settle()
            val key = assertNotNull(obj(rig.sent.last())["pause_check"]?.string)
            when (finish) {
                "play" -> live.transport("r1", RoomCommand.Toggle, RoomControl.Player)
                "ack" -> live.receive(state(initial.copy(playing = false, rev = 2)))
                else -> {
                    live.leave()
                    live.receive(state(initial.copy(members = emptyList(), rev = 2)))
                    live.load()
                }
            }
            val shown = assertNotNull(live.room.value)
            live.receive(checked(initial.copy(rev = 9, playing = !shown.playing), key))
            assertEquals(shown, live.room.value)
        }
    }

    @Test
    fun stalePauseWaitsAfterAnUnrelatedStateEvenWhenTheReplyRepeatsItsRevision() = runTest {
        checkRejectedPause(stateBeforeError = true)
    }

    @Test
    fun stalePauseBeforeStateDoesNotRestartFromThePreviousSnapshot() = runTest {
        checkRejectedPause(stateBeforeError = false)
    }

    private suspend fun TestScope.checkRejectedPause(stateBeforeError: Boolean) {
        val before = room(playing = true, rev = 7)
        val changed = before.copy(queue = before.queue + RoomItem("sc:3", "dj"), rev = 8)
        val rig = joined(before)
        val live = rig.live
        live.transport("r1", RoomCommand.Toggle, RoomControl.Player)
        settle()
        val pauseIndex = rig.follower.followed.lastIndex
        if (stateBeforeError) live.receive(state(changed))
        live.receive("""{"type":"room.error","room":"r1","code":"stale"}""")
        live.receive(state(before)) // дубликат запоздалого кадра до операции
        rig.fire(RoomLive.PREDICT_TTL_MS)
        assertFalse(rig.follower.followed.drop(pauseIndex).any { it.playing })
        assertFalse(live.canPlay("room:r1", "sc:1"))
        assertEquals(CommandResult.Rejected, live.lastCommand?.result)
        assertEquals(RoomLive.roomErrorText("stale"), rig.said.last())
        live.receive(state(changed))
        assertEquals(changed, live.room.value)
        assertTrue(live.canPlay("room:r1", "sc:1"))
        assertFalse(live.awaitingConfirmation.value)
        assertEquals(listOf("pause"), rig.sentOps)
    }

    @Test
    fun localPauseSurvivesRoleChangesTracksReconnectAndHostPlayUntilExplicitReturn() = runTest {
        for (source in RoomControl.entries) {
            val initial = room("other", members = listOf("host"), queue = listOf("a", "b", "c"), playing = true)
            val rig = joined(initial)
            val live = rig.live
            live.transport("r1", RoomCommand.Toggle, source)
            live.transport("r1", RoomCommand.SetPlaying(false), RoomControl.MediaSession)
            assertTrue(live.localPaused.value)
            assertEquals(1, rig.follower.pauses)
            live.receive(state(initial.copy(pos = 1, rev = 2)))
            val asDj = initial.copy(pos = 2, rev = 3, djs = listOf("host"))
            live.receive(state(asDj))
            live.receive(state(asDj.copy(rev = 4, playing = false)))
            rig.rooms = listOf(asDj.copy(rev = 5, playing = true, leader = "host"))
            live.onConnected()
            settle()
            assertTrue(live.localPaused.value)
            assertEquals(0, rig.follower.resyncs)
            live.receive(state(asDj.copy(rev = 6, playing = false)))
            live.transport("r1", RoomCommand.Toggle, source)
            assertEquals(1, rig.follower.resyncs)
            assertFalse(live.localPaused.value)
            assertEquals(false, live.room.value?.playing)
            live.transport("r1", RoomCommand.SetPlaying(false), source)
            assertTrue(live.localPaused.value)
            val previous = live.session
            live.leave()
            assertFalse(live.localPaused.value)
            live.receive(state(asDj.copy(members = emptyList(), rev = 7)))
            live.load()
            live.transport("r1", RoomCommand.Toggle, source, previous)
            settle()
            assertFalse(live.localPaused.value)
            assertEquals(emptyList(), rig.sentOps)
        }
    }

    @Test
    fun miniKeepsReturnAfterTwoTrackChangesWithNoLoadedPersonalEntry() = runTest {
        val initial = room("other", members = listOf("host"), queue = listOf("a", "b", "c"), playing = true)
        val rig = joined(initial)
        val live = rig.live
        live.transport("r1", RoomCommand.Toggle, RoomControl.MiniPlayer)
        live.receive(state(initial.copy(rev = 2, pos = 1)))
        live.receive(state(initial.copy(rev = 3, pos = 2, speed = 1.25)))
        val cleared = PlaybackState(context = "room:r1")
        val controls = RoomControls(live.room.value, live.me, live.localPaused.value)
        val card = assertNotNull(projectMiniPlayer(
            miniPlayerState(cleared, emptySet()), cleared.context, controls,
            mapOf("c" to makeTrack("c", "Сейчас играет C")), live.session, RoomGeneration(1, 2),
        ))
        assertEquals("Сейчас играет C", card.title)
        assertEquals("Пауза у тебя", card.artist)
        assertEquals("Вернуться в эфир", card.toggleLabel)
        assertTrue(card.canToggle)
        assertFalse(card.isPlaying)
        assertEquals("В комнате 1,25×", controls.speedLabel())
        val action = assertNotNull(card.roomReturn)
        action.resume(live, cleared.context, RoomGeneration(1, 3)) // успели выбрать личную очередь
        action.resume(live, "room:r2", RoomGeneration(1, 2))
        assertTrue(live.localPaused.value)
        live.receive(state(initial.copy(rev = 4, pos = 2, playing = false)))
        repeat(2) { action.resume(live, cleared.context, RoomGeneration(1, 2)) }
        assertEquals(1, rig.follower.resyncs)
        assertFalse(live.localPaused.value)
        assertEquals(RoomControl.MiniPlayer, live.lastCommand?.source)
        assertEquals(false, live.room.value?.playing)
        assertEquals(emptyList(), rig.sentOps)
    }

    @Test
    fun miniReturnWorksWithoutMetadataButNeverAfterLeavingOrClearing() = runTest {
        val initial = room("other", members = listOf("host"), playing = true)
        val rig = joined(initial)
        val live = rig.live
        val generation = RoomGeneration(1, 2)
        fun card(context: String = "room:r1") = projectMiniPlayer(
            null, context, RoomControls(live.room.value, live.me, live.localPaused.value),
            emptyMap(), live.session, generation,
        )
        assertNull(card())
        live.transport("r1", RoomCommand.Toggle, RoomControl.Player)
        assertNull(card("Любимые"))
        val held = assertNotNull(card())
        assertEquals("Комната", held.title)
        val oldAction = assertNotNull(held.roomReturn)
        live.receive(state(initial.copy(queue = emptyList(), playing = false, rev = 2)))
        assertNull(card())
        oldAction.resume(live, "room:r1", generation)
        assertTrue(live.localPaused.value)
        live.leave()
        live.receive(state(initial.copy(members = emptyList(), rev = 3)))
        live.load()
        live.transport("r1", RoomCommand.Toggle, RoomControl.Player)
        oldAction.resume(live, "room:r1", generation)
        assertTrue(live.localPaused.value)
        assertNotNull(card()?.roomReturn).resume(live, "room:r1", generation)
        assertFalse(live.localPaused.value)
        assertEquals(1, rig.follower.resyncs)
        assertEquals(true, live.room.value?.playing)
        assertTrue(rig.sentOps.isEmpty())
    }

    @Test
    fun leaderOnLocalPauseStillAdvancesTheSharedQueue() = runTest {
        val rig = Rig(backgroundScope)
        rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = 10_000)
        rig.rooms = listOf(room("other", leader = "host", members = listOf("host"), playing = true))
        rig.live.load()
        settle()
        rig.live.transport("r1", RoomCommand.Toggle, RoomControl.Player)
        rig.fire(10_000L)
        settle()
        assertEquals(listOf("next"), rig.sentOps)
        assertTrue(rig.live.localPaused.value)
    }

    @Test
    fun oldPlayerOrDelayedAudioFocusCannotStartWhileHeldOrBeforeTheAnchor() = runTest {
        val initial = room("other", members = listOf("host"), playing = true).copy(anchor = RoomAnchor(1500, 0))
        val rig = joined(initial)
        val live = rig.live
        assertFalse(live.canPlay("room:r1", "sc:1"))
        rig.localNow = 1500L
        assertTrue(live.canPlay("room:r1", "sc:1"))
        assertFalse(live.canPlay("room:r1", "sc:2"))
        assertFalse(live.canPlay("room:r2", "sc:1"))
        live.transport("r1", RoomCommand.Toggle, RoomControl.Cover)
        assertFalse(live.canPlay("room:r1", "sc:1"))
        live.resyncNow()
        assertTrue(live.canPlay("room:r1", "sc:1"))
        live.onState(initial.copy(rev = 2, playing = false))
        assertFalse(live.canPlay("room:r1", "sc:1"))
        live.leave()
        assertFalse(live.canPlay("room:r1", "sc:1"))
    }

    @Test
    fun oldSpeedGestureCannotOutliveRevisionRoleOrAccount() = runTest {
        val initial = room("other", members = listOf("host")).copy(djs = listOf("host"))
        val rig = joined(initial)
        val live = rig.live
        val session = live.session
        live.onState(initial.copy(rev = 2))
        live.changeSpeed("r1", session, 1, 1.25)
        live.onState(initial.copy(rev = 3, djs = emptyList()))
        live.changeSpeed("r1", session, 3, 1.25)
        live.onState(initial.copy(rev = 4))
        rig.generation++
        live.changeSpeed("r1", session, 4, 1.25)
        live.transport("r1", RoomCommand.Toggle, RoomControl.Widget)
        settle()
        assertFalse(live.localPaused.value)
        assertEquals(emptyList(), rig.sentOps)
    }

    @Test
    fun fastTransportUsesDisplayedRevisionAndSpeedWaitsForConfirmation() = runTest {
        val rig = joined()
        rig.live.op(RoomOp.Play())
        rig.live.op(RoomOp.Pause(0))
        rig.live.op(RoomOp.SpeedSet(1.25))
        settle()
        assertEquals(listOf("play", "pause"), rig.sentOps)
        assertEquals(listOf(1, 2), rig.sent.drop(1).map { obj(it)["client_rev"]!!.jsonPrimitive.int })
        rig.live.receive(state(assertNotNull(rig.live.room.value)))
        rig.live.op(RoomOp.SpeedSet(1.25))
        settle()
        assertEquals("speed.set", rig.sentOps.last())
        assertEquals(3, obj(rig.sent.last())["client_rev"]!!.jsonPrimitive.int)
        assertEquals(1.25, rig.live.room.value?.rate)
        rig.live.receive("""{"type":"room.error","room":"r1","code":"incompatible"}""")
        assertEquals(1.0, rig.live.room.value?.rate)
        assertEquals(RoomLive.roomErrorText("incompatible"), rig.said.last())
    }

    @Test
    fun delayedAdvanceUsesRoomRateAndCannotUndoPause() = runTest {
        val rig = Rig(backgroundScope)
        rig.tracks["sc:1"] = makeTrack("sc:1", "A", durationMs = 10_001)
        rig.rooms = listOf(room(playing = true).copy(speed = 1.25, anchor = RoomAnchor(1500, 0)))
        rig.live.load()
        settle()
        val timer = rig.liveTimers.single { it.ms == 8501L }
        rig.live.op(RoomOp.Pause(0))
        timer.work()
        settle()
        assertEquals(listOf("pause"), rig.sentOps)
        assertEquals(false, rig.live.room.value?.playing)
    }

    @Test
    fun capacityFollowsHostSubscription() {
        val limit = RoomLimit(free = 4, deep = 8)
        assertEquals(4, RoomLive.roomCapacity(limit, memberCount = 2, hostIsMeAndDeep = false))
        assertEquals(8, RoomLive.roomCapacity(limit, memberCount = 2, hostIsMeAndDeep = true))
        assertEquals(8, RoomLive.roomCapacity(limit, memberCount = 5, hostIsMeAndDeep = false))
        assertEquals(RoomLimit(4, 8), RoomLimit.standard)
    }

    @Test
    fun errorTextsHideTechnicalCodes() {
        val fallback = RoomLive.roomErrorText("")
        for (code in listOf(
            "forbidden", "full", "already_open", "not_allowed", "closed", "not_member", "bad_index", "no_user", "not_found",
            "self", "too_many", "no_live", "signed_out", "password_required", "entry_paused",
        )) {
            assertTrue(RoomLive.roomErrorText(code) != fallback, code)
        }
        assertEquals(fallback, RoomLive.roomErrorText("weird_code"))
        assertEquals(RoomLive.roomErrorText("already_open"), RoomLive.failText(ApiError(409, "already_open", "x")))
        assertEquals(fallback, RoomLive.failText(ApiError(0, "account_banned", "бан")))
        assertEquals(fallback, RoomLive.failText(IOException("timeout")))
    }

    @Test
    fun toastKeysAreTranslated() {
        val keys = listOf(
            "{name} предлагает трек в комнату", "{name} зовёт тебя в комнату", "{name} позван в комнату",
            "{name} уже в комнате", "Сначала закрой свою комнату", "Предложение отправлено", "Войти",
        ) + listOf(
            "forbidden", "full", "already_open", "not_allowed", "closed", "not_member", "bad_index", "no_user", "not_found",
            "self", "too_many", "no_live", "signed_out", "password_required", "entry_paused", "",
        ).map { RoomLive.roomErrorText(it) }
        val dir = File(requireNotNull(System.getProperty("sonar.assets")), "i18n")
        for (lang in Lang.translated) {
            val dictionary = I18n.parseDictionary(File(dir, "${lang.code}.json").inputStream())
            val missing = keys.filter { dictionary[it].isNullOrBlank() }
            assertTrue(missing.isEmpty(), "${lang.code}: нет перевода — $missing")
        }
    }
}
