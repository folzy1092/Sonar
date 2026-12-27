package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.RepeatMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Плеер под комнату: чистый план (`RoomPlan`) и «ведение» (`RoomPlayback`) с подделкой плеера — те же случаи,
// что iPhone `RoomPlaybackTests` и ПК `room-playback.test.ts`. Время виртуальное (runTest), ничего не спит.
@OptIn(ExperimentalCoroutinesApi::class)
class RoomPlaybackTest {
    // --- помощники

    private fun room(
        queue: List<String> = listOf("sc:1", "sc:2"),
        playing: Boolean = true,
        serverTs: Long = 1000,
        position: Long = 0,
        pos: Int = 0,
        closed: Boolean = false,
        rev: Int = 1,
    ): Room = RoomCore.newRoom("r1", RoomMember(username = "host"), queue, serverTs).copy(
        playing = playing,
        anchor = RoomAnchor(serverTs = serverTs, position = position),
        pos = pos,
        closed = closed,
        rev = rev,
    )

    private fun local(
        ref: String? = "sc:1",
        at: Long = 0,
        duration: Long = 200_000,
        playing: Boolean = false,
    ) = RoomLocal(ref = ref, positionMs = at, durationMs = duration, playing = playing)

    // --- контекст

    @Test
    fun contextMarksRoomPlayback() {
        assertEquals("room:abc", RoomContext.of("abc"))
        assertTrue(RoomContext.isRoom("room:abc"))
        assertFalse(RoomContext.isRoom("Любимые"))
        assertFalse(RoomContext.isRoom(""))
        assertFalse(RoomContext.isRoom(null))
    }

    // --- план

    @Test
    fun planIsIdleForEmptyOrClosedRoom() {
        assertEquals(RoomPlan.idle, RoomPlan.make(room(queue = emptyList()), local(null), 5000))
        assertEquals(RoomPlan.idle, RoomPlan.make(room(closed = true), local(), 5000))
        assertNull(RoomPlan.currentRef(room(queue = emptyList())))
        assertNull(RoomPlan.currentRef(room(closed = true)))
        assertEquals("sc:2", RoomPlan.currentRef(room(pos = 1)))
    }

    @Test
    fun planLoadsTrackOfRoomWhenPlayerHasAnother() {
        val plan = RoomPlan.make(room(), local("sc:9"), 5000)
        assertEquals("sc:1", plan.load)
        assertFalse(plan.play)
        assertNull(plan.seekMs)
        assertEquals("sc:1", RoomPlan.make(room(), local(null), 5000).load)
    }

    @Test
    fun planStopsAtTrackEndWithoutReloading() {
        // лидер играет с 1000, к 5000 прошло 4 с, а трек всего 3 с — стоим, трек не перезагружаем
        val plan = RoomPlan.make(room(), local(at = 3000, duration = 3000, playing = true), 5000)
        assertEquals(RoomPlan.idle, plan)
        assertNull(plan.load)
        assertFalse(plan.play)
    }

    @Test
    fun planWaitsAtRealTrackEndWithinEpsilon() {
        // до конца реального трека меньше запаса — трек у лидера кончился, хвост не крутим и не перезагружаем
        val near = RoomPlan.make(room(), local(at = 199_000, duration = 200_000, playing = true), 200_900)
        assertEquals(RoomPlan.idle, near)
        // заметно раньше конца — играем как обычно
        val early = RoomPlan.make(room(), local(at = 198_000, duration = 200_000, playing = true), 199_000)
        assertTrue(early.play)
    }

    @Test
    fun planKeepsPlayingWhenInSync() {
        val plan = RoomPlan.make(room(), local(at = 4100, playing = true), 5000)
        assertTrue(plan.play)
        assertNull(plan.seekMs)
        assertEquals(1.0, plan.rate)
        assertNull(plan.startInMs)
    }

    @Test
    fun planNudgesRateForSmallDrift() {
        val behind = RoomPlan.make(room(), local(at = 3000, playing = true), 5000) // цель 4000, отстаём на 1 с
        assertTrue(behind.play)
        assertTrue(abs(behind.rate - (1 + RoomSync.RATE)) < 1e-9)
        assertNull(behind.seekMs)
        val ahead = RoomPlan.make(room(), local(at = 5000, playing = true), 5000) // убежали на 1 с
        assertTrue(abs(ahead.rate - (1 - RoomSync.RATE)) < 1e-9)
    }

    @Test
    fun planSeeksForBigDriftAndOnPause() {
        val far = RoomPlan.make(room(), local(at = 0, playing = true), 30_000)
        assertEquals(29_000L, far.seekMs)
        assertTrue(far.play)
        val paused = RoomPlan.make(room(playing = false, position = 12_000), local(at = 0, playing = true), 30_000)
        assertEquals(12_000L, paused.seekMs)
        assertFalse(paused.play)
    }

    @Test
    fun forcedPlanSeeksToAnchorEvenWhenInSync() {
        // цель 4000, мы на 4100 — обычно ничего не трогаем, «Синхронизировать» всё равно перематывает
        assertNull(RoomPlan.make(room(), local(at = 4100, playing = true), 5000).seekMs)
        val plan = RoomPlan.make(room(), local(at = 4100, playing = true), 5000, force = true)
        assertEquals(4000L, plan.seekMs)
        assertTrue(plan.play)
        assertEquals(1.0, plan.rate)
    }

    @Test
    fun forcedPlanReplacesNudgeWithSeek() {
        val plan = RoomPlan.make(room(), local(at = 3000, playing = true), 5000, force = true) // отстаём на 1 с
        assertEquals(4000L, plan.seekMs)
        assertEquals(1.0, plan.rate)
        assertTrue(plan.play)
    }

    @Test
    fun forcedPlanOnPausedRoomSeeksAndStaysPaused() {
        val plan = RoomPlan.make(room(playing = false, position = 12_000), local(at = 12_000), 30_000, force = true)
        assertEquals(12_000L, plan.seekMs)
        assertFalse(plan.play)
    }

    @Test
    fun forcedPlanKeepsLoadWaitAndTrackEnd() {
        assertEquals("sc:1", RoomPlan.make(room(), local("sc:9"), 5000, force = true).load)
        assertEquals(1000L, RoomPlan.make(room(serverTs = 7000), local(at = 0), 6000, force = true).startInMs)
        val end = RoomPlan.make(room(), local(at = 3000, duration = 3000, playing = true), 5000, force = true)
        assertEquals(RoomPlan.idle, end)
    }

    @Test
    fun rateLimitSeeksOnlyWhenNudgeCannotCorrectDrift() {
        val room = room().copy(speed = 2.0)
        assertEquals(20_000L, RoomPlan.make(room, local(at = 19_000), 11_000).seekMs)
        assertNull(RoomPlan.make(room, local(at = 21_000), 11_000).seekMs)
        val slow = room.copy(speed = 0.5)
        assertEquals(5000L, RoomPlan.make(slow, local(at = 6000), 11_000).seekMs)
        val behind = RoomPlan.make(slow, local(at = 4000), 11_000)
        assertNull(behind.seekMs)
        assertEquals(0.515, behind.rate)
    }

    @Test
    fun sharedSpeedComposesWithDriftAndManualSyncUsesOnlyTheBaseRate() {
        val room = room().copy(speed = 1.25)
        assertEquals(1.25, RoomPlan.make(room, local(at = 12_500), 11_000).rate)
        assertEquals(1.25 * 1.03, RoomPlan.make(room, local(at = 12_000), 11_000).rate)
        assertEquals(1.25 * 0.97, RoomPlan.make(room, local(at = 13_000), 11_000).rate)
        assertEquals(1.25, RoomPlan.make(room, local(at = 12_000), 11_000, force = true).rate)
        assertEquals(2.0, RoomPlan.make(room.copy(speed = 2.0), local(at = 19_500), 11_000).rate)
        assertEquals(0.5, RoomPlan.make(room.copy(speed = 0.5), local(at = 5500), 11_000).rate)
        assertEquals(1.25, RoomPlan.make(room.copy(playing = false), local(), 11_000).rate)
    }

    @Test
    fun planWaitsForFutureAnchor() {
        val plan = RoomPlan.make(room(serverTs = 7000), local(at = 0), 6000)
        assertEquals(1000L, plan.startInMs)
        assertFalse(plan.play)
        assertNull(plan.seekMs)
        // трек уже тронулся с места или играет — сначала в начало
        assertEquals(0L, RoomPlan.make(room(serverTs = 7000), local(at = 5000), 6000).seekMs)
        assertEquals(0L, RoomPlan.make(room(serverTs = 7000), local(at = 0, playing = true), 6000).seekMs)
    }

    // --- ведение

    private class FakePlayer : RoomPlayer {
        override var generation = RoomGeneration(0, 0)
        var state: RoomLocal? = null
        var prepared: RoomOverlap? = null
        override suspend fun prepareBlend(room: Room, track: Track, stale: () -> Boolean): RoomOverlap? {
            calls += "prepare:" + track.ref
            return prepared
        }

        var opening = false
        var result = RoomOpen.Opened
        val calls = mutableListOf<String>()
        override var pausedOutsideRoom = false
        override var lastFailedRef: String? = null

        /** resume ничего не включает: трек не открывается. */
        var stuck = false

        override fun local(inRoom: String): RoomLocal? = state
        override val isOpening: Boolean get() = opening

        override fun open(track: Track, inRoom: String): RoomOpen {
            calls += "open:${track.ref}"
            if (result != RoomOpen.Opened) return result
            state = RoomLocal(ref = track.ref, positionMs = 0, durationMs = track.durationMs.toLong(), playing = false)
            return RoomOpen.Opened
        }

        override fun syncRate(rate: Double?) {
            calls += "rate:${rate?.toString() ?: "nil"}"
        }

        override fun seek(toMs: Long) {
            calls += "seek:$toMs"
        }

        override fun resume() {
            calls += "resume"
            pausedOutsideRoom = false
            if (!stuck) state = state?.copy(playing = true)
        }

        override fun pauseForRoom() {
            calls += "pause"
            state = state?.copy(playing = false)
        }

        override fun releaseRoomHold() {
            calls += "release"
            pausedOutsideRoom = false
        }

        override fun stopRoom(inRoom: String, leaving: Boolean) {
            calls += if (leaving) "end" else "clear"
            state = null
            opening = false
        }
    }

    private class PairDecks : RoomOverlap {
        override var lengthA = 30000L
        override var lengthB = 30000L
        override var valid = true
        val frames = mutableListOf<RoomBlend.Frame>()
        var paused = false
        var accepted = false
        override fun pause() { paused = true }
        override fun promote(): Boolean { accepted = true; return true }
        override fun close() { valid = false }
        override fun render(frame: RoomBlend.Frame) {
            frames += frame
            paused = !frame.runB
        }
    }

    @Test
    fun preparesOnceUsesLiveClockAndHandsOffDuplicateOnlyOnServerEntry() = runTest {
        val pair = PairDecks()
        val player = FakePlayer().apply {
            state = RoomLocal("sc:1", 26000, 30000, true)
            prepared = pair
        }
        val replies = mutableListOf<Boolean>()
        var now = 27000L
        val playback = RoomPlayback(player, ::makeTrack, { now }, backgroundScope) { _, ok -> replies += ok }
        playback.follow(blendRoom())
        runCurrent()
        assertEquals(listOf(true), replies)
        assertTrue(pair.frames.isEmpty())
        playback.follow(blendRoom("armed").copy(rev = 11))
        advanceTimeBy(110)
        assertEquals(3100L, pair.frames.last().bMs)
        assertTrue(pair.frames.last().runB)
        playback.pauseLocally()
        assertTrue(pair.paused)
        now = 29000
        advanceTimeBy(60)
        assertFalse(pair.frames.last().runB)
        playback.resyncNow()
        advanceTimeBy(40)
        assertEquals(5100L, pair.frames.last().bMs)
        assertTrue(pair.frames.last().runB)
        assertEquals(1, player.calls.count { it.startsWith("prepare:") })
        now = 31500
        advanceTimeBy(1000)
        assertTrue(pair.frames.last().finished)
        assertFalse(pair.accepted)
        playback.follow(blendRoom().copy(rev = 12, blend = null, pos = 1, anchor = RoomAnchor(now, 7600)))
        runCurrent()
        assertTrue(pair.accepted)
        assertFalse(player.calls.any { it == "clear" || it.startsWith("open:") })
        playback.stop()
    }

    @Test
    fun missingAOrBAndChangedLengthRejectInsteadOfBlockingTheRoom() = runTest {
        for (failure in listOf("a", "b", "short-a", "long-b", "denied")) {
            val pair = PairDecks().apply {
                if (failure == "short-a") lengthA -= 101
                if (failure == "long-b") lengthB += 101
            }
            val player = FakePlayer().apply {
                if (failure == "a") lastFailedRef = "sc:1"
                else state = RoomLocal("sc:1", 1000, 30000, true)
                if (failure != "denied") prepared = pair
            }
            val replies = mutableListOf<Boolean>()
            val playback = RoomPlayback(player, { makeTrack(it).copy(available = failure != "b") },
                { 2000L }, backgroundScope) { _, ok -> replies += ok }
            playback.follow(blendRoom())
            runCurrent()
            assertEquals(listOf(false), replies, failure)
            assertTrue(pair.frames.isEmpty())
            assertFalse(pair.accepted)
            playback.stop()
        }
    }

    @Test
    fun missingOriginalWhenBIsAvailableRejectsWithoutWaitingForWholeTimeout() = runTest {
        val source = blendRoom().let {
            it.copy(queue = listOf(it.queue.first(), it.queue.last().copy(ref = "sc:2")))
        }
        val player = FakePlayer().apply { prepared = PairDecks() }
        val replies = mutableListOf<Boolean>()
        val playback = RoomPlayback(player, { if (it == "sc:1") error("no source") else makeTrack(it) },
            { 2000L }, backgroundScope) { _, ok -> replies += ok }
        playback.follow(source)
        advanceTimeBy(200)
        assertEquals(listOf(false), replies)
        assertFalse(player.calls.any { it.startsWith("prepare:") })
        playback.stop()
    }

    @Test
    fun differentEntryAndPersonalQueueRevokePreparedBWithoutPromotion() = runTest {
        for (personal in listOf(true, false)) {
            val pair = PairDecks()
            val player = FakePlayer().apply {
                state = RoomLocal("sc:1", 26000, 30000, true)
                prepared = pair
            }
            val playback = RoomPlayback(player, ::makeTrack, { 27000L }, backgroundScope)
            playback.follow(blendRoom("armed"))
            runCurrent()
            if (personal) player.generation = RoomGeneration(0, 1)
            else playback.follow(blendRoom().copy(rev = 11, pos = 1, blend = null,
                queue = listOf(RoomItem("sc:1", "host", "r2"), RoomItem("sc:1", "host", "r4"))))
            advanceTimeBy(200)
            assertFalse(pair.valid)
            assertFalse(pair.accepted)
            playback.stop()
        }
    }

    private class Counter {
        val resolved = mutableListOf<String>()
    }

    private fun makeTrack(ref: String) = Track(ref = ref, title = ref, artist = "A", durationMs = 200_000)

    /** Следовать за комнатой в `backgroundScope`: секундный цикл гаснет вместе с тестом. */
    private suspend fun TestScope.follow(
        room: Room,
        player: FakePlayer,
        serverNow: Long = 1000,
        counter: Counter = Counter(),
        found: Boolean = true,
    ): RoomPlayback {
        val playback = RoomPlayback(
            player = player,
            resolve = { ref ->
                counter.resolved += ref
                if (found) makeTrack(ref) else null
            },
            serverNow = { serverNow },
            scope = backgroundScope,
        )
        playback.follow(room)
        playback.run()
        runCurrent()
        return playback
    }

    @Test
    fun loadsRoomTrackAndStartsPlaying() = runTest {
        val player = FakePlayer()
        val playback = follow(room(), player)
        assertEquals("open:sc:1", player.calls.first())
        assertTrue("resume" in player.calls)
        assertEquals(true, player.state?.playing)
        playback.stop()
    }

    @Test
    fun doesNothingForRoomWithoutTrack() = runTest {
        val player = FakePlayer()
        val playback = follow(room(queue = emptyList()), player)
        assertEquals(emptyList(), player.calls)
        playback.stop()
    }

    @Test
    fun stopsAtTrackEnd() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 3000, durationMs = 3000, playing = true)
        val playback = follow(room(), player, serverNow = 5000)
        assertTrue("pause" in player.calls)
        assertFalse(player.calls.any { it.startsWith("open") || it == "resume" })
        playback.stop()
    }

    @Test
    fun pausedRoomPausesPlayerAndSeeksToAnchor() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 0, durationMs = 200_000, playing = true)
        val playback = follow(room(playing = false, position = 12_000), player, serverNow = 5000)
        assertTrue("seek:12000" in player.calls)
        assertTrue("pause" in player.calls)
        playback.stop()
    }

    @Test
    fun waitsForPlayerWhileItOpensTrack() = runTest {
        val player = FakePlayer()
        player.opening = true
        val counter = Counter()
        val playback = follow(room(), player, counter = counter)
        assertEquals(emptyList(), player.calls)
        assertEquals(emptyList(), counter.resolved)
        playback.stop()
    }

    @Test
    fun missingTrackIsNotRequestedAgain() = runTest {
        val player = FakePlayer()
        val counter = Counter()
        val playback = follow(room(), player, counter = counter, found = false)
        playback.run()
        playback.run()
        assertEquals(listOf("sc:1"), counter.resolved)
        assertEquals(emptyList(), player.calls)
        playback.stop()
    }

    @Test
    fun refusedOpenDoesNotLoop() = runTest {
        val player = FakePlayer()
        player.result = RoomOpen.Failed
        val counter = Counter()
        val playback = follow(room(), player, counter = counter)
        playback.run()
        assertEquals(1, player.calls.count { it.startsWith("open") })
        playback.stop()
    }

    @Test
    fun queuedOpenIsNotMarkedMissingAndNextStepOpensAgain() = runTest {
        val player = FakePlayer()
        player.result = RoomOpen.Queued
        val playback = follow(room(), player)
        val opens = { player.calls.count { it == "open:sc:1" } }
        val first = opens()
        assertTrue(first >= 1)

        // сервис ещё не поднят: каждый следующий шаг пробует снова, а не сидит в тишине
        playback.run()
        assertEquals(first + 1, opens())

        // сервис поднялся и взял команду — трек играет под комнату
        player.result = RoomOpen.Opened
        playback.run()
        assertEquals(first + 2, opens())
        assertTrue("resume" in player.calls)
        playback.stop()
    }

    @Test
    fun queuedOpenDoesNotSpinInsideOneStep() = runTest {
        val player = FakePlayer()
        player.result = RoomOpen.Queued
        val playback = follow(room(), player)
        val before = player.calls.count { it.startsWith("open") }
        // `again` не ставится: один проход — один open
        playback.run()
        assertEquals(before + 1, player.calls.count { it.startsWith("open") })
        playback.stop()
    }

    @Test
    fun failedOpenIsMarkedMissingUntilTrackChanges() = runTest {
        val player = FakePlayer()
        player.result = RoomOpen.Failed
        val playback = follow(room(), player)
        val before = player.calls.count { it == "open:sc:1" }
        playback.run()
        playback.run()
        assertEquals(before, player.calls.count { it == "open:sc:1" })
        playback.stop()
    }

    @Test
    fun movingCurrentEntryPreservesPlaybackButTheNextCopyIsOpenedAgain() = runTest {
        val player = FakePlayer()
        val initial = room(queue = listOf("sc:1", "sc:1"), position = 31_000)
        val playback = follow(initial, player)
        player.calls.clear()
        val moved = initial.copy(pos = 1, queue = initial.queue.reversed(), rev = 2)
        playback.follow(moved)
        runCurrent()
        assertFalse("clear" in player.calls)
        assertFalse("open:sc:1" in player.calls)
        playback.follow(moved.copy(pos = 0, rev = 3, anchor = RoomAnchor(1000, 0)))
        runCurrent()
        assertEquals(1, player.calls.count { it == "clear" })
        assertEquals(1, player.calls.count { it == "open:sc:1" })
        assertEquals(0L, player.state?.positionMs)
        playback.stop()
    }

    @Test
    fun guestHoldBlocksBothTrackChangesHostResumeAndScheduledStartForThirtySeconds() = runTest {
        val player = FakePlayer()
        var now = 1000L
        val playback = RoomPlayback(player, { makeTrack(it) }, { now }, backgroundScope)
        val initial = room(queue = listOf("a","b","c"), serverTs = 1200)
        playback.follow(initial)
        runCurrent()
        playback.pauseLocally()
        player.calls.clear()
        now = 1500
        advanceTimeBy(500)
        playback.follow(initial.copy(rev = 2, pos = 1))
        runCurrent()
        playback.follow(initial.copy(rev = 3, pos = 2))
        playback.follow(initial.copy(rev = 4, pos = 2, playing = false))
        playback.follow(initial.copy(rev = 5, pos = 2))
        now = 31_200
        advanceTimeBy(30_000)
        runCurrent()
        assertFalse(player.calls.any { it.startsWith("open:") || it == "resume" })
        playback.resyncNow()
        runCurrent()
        assertEquals("c", player.state?.ref)
        assertTrue("seek:30000" in player.calls)
        assertEquals(1, player.calls.count { it == "resume" })
        playback.stop()
    }

    @Test
    fun guestHoldCancelsResolutionAndReturnAtHostPauseWaitsForSharedPlay() = runTest {
        val player = FakePlayer()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val playback = RoomPlayback(player, { gate.await(); makeTrack(it) }, { 1000L }, backgroundScope)
        playback.follow(room())
        runCurrent()
        playback.pauseLocally()
        gate.complete(Unit)
        runCurrent()
        assertFalse(player.calls.any { it.startsWith("open:") })
        playback.follow(room(rev = 2, playing = false, position = 1))
        playback.resyncNow()
        runCurrent()
        assertTrue("seek:1" in player.calls)
        assertFalse("resume" in player.calls)
        playback.follow(room(rev = 3, playing = true, position = 1))
        runCurrent()
        assertEquals(true, player.state?.playing)
        playback.pauseLocally()
        assertEquals(false, player.state?.playing)
        playback.stop()
        playback.follow(room())
        runCurrent()
        assertEquals(true, player.state?.playing)
        playback.stop()
    }

    @Test
    fun sharedPauseSilencesTheOpeningTrackBeforeTheNextTick() = runTest {
        val player = FakePlayer()
        val playback = RoomPlayback(player, { makeTrack(it) }, { 1000L }, backgroundScope)
        playback.follow(room())
        runCurrent()
        assertEquals(true, player.state?.playing)
        player.opening = true
        playback.follow(room(rev = 2, playing = false))
        assertEquals(false, player.state?.playing)
        player.opening = false
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, player.calls.count { it == "resume" })
        playback.stop()
    }

    @Test
    fun manualQueueDuringResolveBlocksOpeningAndTicksUntilExplicitResync() = runTest {
        val player = FakePlayer()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        val playback = RoomPlayback(player, {
            calls++
            gate.await()
            makeTrack(it)
        }, { 1000L }, backgroundScope)
        playback.follow(room())
        runCurrent()
        assertEquals(1, calls)
        player.generation = RoomGeneration(0, 1)
        gate.complete(Unit)
        runCurrent()
        playback.follow(room(rev = 2))
        advanceTimeBy(3000)
        runCurrent()
        assertFalse("open:sc:1" in player.calls)
        assertEquals(1, calls)
        playback.resyncNow()
        runCurrent()
        assertEquals(2, calls)
        assertEquals(true, player.state?.playing)
        playback.stop()
    }

    @Test
    fun manualQueueAfterOpenCannotBeOverwrittenByTickOrNextRoomState() = runTest {
        val player = FakePlayer()
        val playback = follow(room(), player)
        player.calls.clear()
        player.state = null
        player.generation = RoomGeneration(0, 1)
        advanceTimeBy(1100)
        playback.follow(room(pos = 1, rev = 2))
        runCurrent()
        assertFalse(player.calls.any { it.startsWith("open:") })
        playback.resyncNow()
        runCurrent()
        assertEquals("sc:2", player.state?.ref)
        playback.stop()
    }

    @Test
    fun returningToSameAccountCannotReviveTheOldResolution() = runTest {
        val player = FakePlayer()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val playback = RoomPlayback(player, { gate.await(); makeTrack(it) }, { 1000L }, backgroundScope)
        playback.follow(room())
        runCurrent()
        player.generation = RoomGeneration(1, 0)
        player.generation = RoomGeneration(2, 0)
        gate.complete(Unit)
        playback.resyncNow()
        advanceTimeBy(2100)
        runCurrent()
        assertFalse("open:sc:1" in player.calls)
        playback.stop()
        playback.follow(room())
        runCurrent()
        assertEquals(true, player.state?.playing)
        playback.stop()
    }

    @Test
    fun firstEmptySnapshotAlsoStopsAnOldRoomTrackStillOpeningInService() = runTest {
        val player = FakePlayer()
        player.opening = true
        player.state = local(playing = true)
        val playback = follow(room(queue = emptyList(), playing = false), player)
        assertEquals(listOf("clear"), player.calls)
        assertNull(player.state)
        playback.stop()
    }

    @Test
    fun legacySnapshotDistinguishesRepeatedRefsByIndex() = runTest {
        val player = FakePlayer()
        val initial = room().copy(queue = List(2) { RoomItem("sc:1", "host") })
        val playback = follow(initial, player)
        player.calls.clear()
        playback.follow(initial.copy(pos = 1, rev = 2))
        runCurrent()
        assertEquals(1, player.calls.count { it == "open:sc:1" })
        playback.stop()
    }

    @Test
    fun clearStopsAnOpeningTrackImmediatelyAndNextAdditionStaysPaused() = runTest {
        val player = FakePlayer()
        val playback = follow(room(), player)
        player.opening = true
        player.calls.clear()
        playback.follow(room(queue = emptyList(), playing = false, rev = 2))
        assertNull(player.state)
        assertTrue("clear" in player.calls)
        playback.follow(room(queue = listOf("sc:1"), playing = false, rev = 3))
        runCurrent()
        assertEquals(false, player.state?.playing)
        assertFalse("resume" in player.calls)
        playback.stop()
    }

    @Test
    fun lateResolutionCannotOpenAfterClearOrClose() = runTest {
        for (closed in listOf(false, true)) {
            val player = FakePlayer()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val playback = RoomPlayback(player, { gate.await(); makeTrack(it) }, { 1000L }, backgroundScope)
            playback.follow(room())
            runCurrent()
            playback.follow(room(queue = emptyList(), playing = false, closed = closed, rev = 2))
            gate.complete(Unit)
            runCurrent()
            assertFalse("open:sc:1" in player.calls)
            assertNull(player.state)
            playback.stop()
        }
    }

    @Test
    fun closedRoomStopsPlayerAndReleasesRate() = runTest {
        val player = FakePlayer()
        val playback = follow(room(), player)
        player.calls.clear()
        playback.follow(room(closed = true))
        assertEquals(listOf("rate:nil", "end"), player.calls)
        playback.stop()
    }

    @Test
    fun stopReleasesRateAndEndsRoom() = runTest {
        val player = FakePlayer()
        val playback = follow(room(queue = emptyList()), player)
        playback.stop()
        assertEquals(listOf("rate:nil", "end"), player.calls)
    }

    @Test
    fun failedTrackIsRetriedOnlyOnNewStart() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 0, durationMs = 200_000, playing = false)
        player.lastFailedRef = "sc:1"
        player.stuck = true
        val playback = follow(room(rev = 1), player)
        playback.run()
        playback.run()
        assertFalse("resume" in player.calls) // провал уже показан, каждую секунду не повторяем
        val voted = room(rev = 2).copy(members = listOf(RoomMember("host", queueEditor = false, voteEntry = "q1")))
        playback.follow(voted)
        playback.run()
        playback.follow(voted.copy(rev = 3, members = listOf(voted.members.single().copy(nextReady = true))))
        playback.run()
        assertFalse("resume" in player.calls)
        playback.follow(room(rev = 4, playing = false))
        playback.follow(room(rev = 5))
        playback.run()
        playback.run()
        assertEquals(1, player.calls.count { it == "resume" }) // новое состояние — одна попытка
        playback.stop()
    }

    @Test
    fun healthyTrackResumesAfterEarlierFailureOfAnother() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 0, durationMs = 200_000, playing = false)
        player.lastFailedRef = "sc:9"
        val playback = follow(room(), player)
        assertTrue("resume" in player.calls)
        playback.stop()
    }

    @Test
    fun systemPauseIsNotLiftedByVotesOrQueueChanges() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 0, durationMs = 200_000, playing = false)
        player.pausedOutsideRoom = true // наушники, таймер сна, звонок или сам человек
        val playback = follow(room(rev = 1), player)
        playback.run()
        playback.run()
        assertFalse("resume" in player.calls)
        playback.follow(room(rev = 1)) // тот же rev — повтор снимка, пауза остаётся
        playback.run()
        assertFalse("resume" in player.calls)
        playback.follow(room(rev = 2))
        playback.run()
        val voted = room(rev = 3).copy(members = listOf(RoomMember("host", queueEditor = false, voteEntry = "q1")))
        playback.follow(voted)
        playback.run()
        playback.follow(voted.copy(rev = 4, members = listOf(voted.members.single().copy(nextReady = false))))
        playback.follow(room(rev = 5, queue = listOf("sc:1", "sc:3")))
        playback.run()
        assertFalse("release" in player.calls)
        assertFalse("resume" in player.calls)
        playback.follow(room(rev = 6, playing = false))
        playback.follow(room(rev = 7))
        playback.run()
        assertTrue("release" in player.calls)
        assertTrue("resume" in player.calls)
        playback.stop()
    }

    @Test
    fun roomPauseStillPausesPlayerDespiteHold() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 0, durationMs = 200_000, playing = true)
        player.pausedOutsideRoom = true
        val playback = follow(room(playing = false), player)
        assertTrue("pause" in player.calls)
        playback.stop()
    }

    @Test
    fun resyncNowSeeksToAnchorOnceWithoutWaitingForTick() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 4100, durationMs = 200_000, playing = true)
        val playback = follow(room(), player, serverNow = 5000) // цель 4000: расхождение мелкое, seek не нужен
        assertFalse(player.calls.any { it.startsWith("seek") })
        playback.resyncNow()
        runCurrent()
        assertEquals(1, player.calls.count { it == "seek:4000" })
        // следующий шаг — обычный: перемотки по кругу нет
        player.calls.clear()
        playback.run()
        assertFalse(player.calls.any { it.startsWith("seek") })
        playback.stop()
    }

    @Test
    fun resyncNowWaitsWhilePlayerOpensTrack() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 4100, durationMs = 200_000, playing = true)
        player.opening = true
        val playback = follow(room(), player, serverNow = 5000)
        playback.resyncNow()
        runCurrent()
        assertFalse(player.calls.any { it.startsWith("seek") }) // плеер занят — просьба ждёт
        player.opening = false
        playback.run()
        assertTrue("seek:4000" in player.calls)
        playback.stop()
    }

    @Test
    fun resyncNowLiftsOutsidePauseAndResumes() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 4100, durationMs = 200_000, playing = false)
        player.pausedOutsideRoom = true // человек поставил на паузу сам (наушники, звонок)
        val playback = follow(room(), player, serverNow = 5000)
        assertFalse("resume" in player.calls) // комната чужую паузу не снимает
        playback.resyncNow()
        runCurrent()
        assertTrue("release" in player.calls)
        assertTrue("seek:4000" in player.calls)
        assertTrue("resume" in player.calls)
        playback.stop()
    }

    @Test
    fun resyncExplicitlyRetriesAMissingTrackOnce() = runTest {
        val player = FakePlayer()
        var attempts = 0
        val playback = RoomPlayback(player, { ref ->
            attempts++
            if (attempts == 1) null else makeTrack(ref)
        }, { 1000L }, backgroundScope)
        playback.follow(room())
        advanceTimeBy(2100)
        assertEquals(1, attempts)
        playback.resyncNow()
        runCurrent()
        assertEquals(2, attempts)
        assertEquals("sc:1", player.state?.ref)
        assertEquals(true, player.state?.playing)
        playback.stop()
    }

    @Test
    fun resyncNowIsDroppedWhenRoomTrackIsMissing() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:9", positionMs = 0, durationMs = 200_000, playing = true) // в плеере чужой трек
        val playback = follow(room(), player, serverNow = 5000, found = false) // sc:1 не нашли — он «пропавший»
        playback.resyncNow()
        runCurrent() // повторный поиск ничего не нашёл, флаг гасится
        // трек комнаты появился в плеере сам: перемотки по старой просьбе нет
        player.state = RoomLocal(ref = "sc:1", positionMs = 4100, durationMs = 200_000, playing = true)
        player.calls.clear()
        playback.run()
        assertFalse(player.calls.any { it.startsWith("seek") })
        playback.stop()
    }

    @Test
    fun resyncNowAfterStopDoesNothing() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 0, durationMs = 200_000, playing = true)
        val playback = follow(room(), player, serverNow = 5000)
        playback.stop()
        player.calls.clear()
        playback.resyncNow()
        runCurrent()
        assertEquals(emptyList(), player.calls)
    }

    // --- цикл раз в секунду и таймер старта (виртуальное время)

    @Test
    fun tickSyncsPlayerEverySecondUntilStopped() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 0, durationMs = 200_000, playing = true)
        val playback = follow(room(), player)
        player.calls.clear()
        advanceTimeBy(RoomPlayback.TICK_MS + 1)
        assertEquals(listOf("rate:1.0"), player.calls)
        advanceTimeBy(RoomPlayback.TICK_MS)
        assertEquals(listOf("rate:1.0", "rate:1.0"), player.calls)
        playback.stop()
        player.calls.clear()
        advanceTimeBy(5 * RoomPlayback.TICK_MS)
        assertEquals(emptyList(), player.calls)
    }

    @Test
    fun futureAnchorPausesAndStartsPlayerOnTime() = runTest {
        val player = FakePlayer()
        player.state = RoomLocal(ref = "sc:1", positionMs = 0, durationMs = 200_000, playing = false)
        var now = 6000L
        val playback = RoomPlayback(player, { makeTrack(it) }, { now }, backgroundScope)
        playback.follow(room(serverTs = 7000))
        runCurrent()
        assertTrue("pause" in player.calls)
        assertFalse("resume" in player.calls)
        now = 7000
        advanceTimeBy(1000)
        runCurrent()
        assertTrue("resume" in player.calls)
        playback.stop()
    }

    // --- правила плеера в комнате (движок тяжёлый — решения вынесены в чистые функции)

    @Test
    fun loopIsOffInRoomOnly() {
        assertEquals(RepeatMode.Off, RoomRules.loop(RepeatMode.All, inRoom = true))
        assertEquals(RepeatMode.Off, RoomRules.loop(RepeatMode.One, inRoom = true))
        assertEquals(RepeatMode.All, RoomRules.loop(RepeatMode.All, inRoom = false))
        assertEquals(RepeatMode.One, RoomRules.loop(RepeatMode.One, inRoom = false))
    }

    @Test
    fun roomContextIsCutFromRestoredSnapshot() {
        assertEquals("", RoomRules.restoredContext("room:abc"))
        assertEquals("Любимые", RoomRules.restoredContext("Любимые"))
        assertEquals("", RoomRules.restoredContext(""))
    }

    @Test
    fun rateInRoomIsAlwaysRoomRate() {
        assertEquals(1f, RoomRules.rate(own = 1.5f, inRoom = true, roomRate = null))
        assertEquals(1.03f, RoomRules.rate(own = 1.5f, inRoom = true, roomRate = 1.03f))
        assertEquals(1.5f, RoomRules.rate(own = 1.5f, inRoom = false, roomRate = 1.03f))
    }

    @Test
    fun soundRateWrittenToTrackIsSavedOneNotRoomRate() {
        assertEquals(0.8, RoomRules.soundRate(current = 1.03f, inRoom = true, saved = 0.8))
        assertEquals(1.0, RoomRules.soundRate(current = 1.03f, inRoom = true, saved = null))
        assertEquals(1.25, RoomRules.soundRate(current = 1.25f, inRoom = false, saved = 0.8))
    }
}
