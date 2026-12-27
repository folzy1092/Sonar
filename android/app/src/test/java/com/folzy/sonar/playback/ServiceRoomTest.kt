package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.rooms.RoomOpen
import com.folzy.sonar.core.rooms.RoomRules
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

// Комната со стороны плеера: правила «в комнате», переходы «паузы не от комнаты», `ServiceRoomPlayer` поверх состояния и
// команд. Сам сервис и ExoPlayer в JVM не поднять — смотрим чистые части и что команда встала в очередь ожидания.

class ServiceRoomTest {
    private val a = Track(ref = "a", title = "A", artist = "X", durationMs = 1000)
    private var waitingBefore = 0
    private val originalOnMain = PlaybackCommands.onMain
    private val originalPoster = PlaybackCommands.poster

    @Before
    fun setUp() {
        PlaybackCommands.poster = { it() }
        PlaybackCommands.onMain = { true }
        PlaybackCommands.clearWaiting()
        waitingBefore = PlaybackCommands.waitingCount
    }

    @After
    fun tearDown() {
        PlaybackCommands.clearWaiting()
        PlaybackCommands.poster = originalPoster
        PlaybackCommands.onMain = originalOnMain
        PlaybackCommands.forwarder = null
    }

    private val queued get() = PlaybackCommands.waitingCount - waitingBefore

    private fun roomState(id: String = "r1", playing: Boolean = true) = PlaybackState(
        current = a,
        isPlaying = playing,
        positionMs = 4000,
        durationMs = 9000,
        context = RoomContext.of(id),
    )

    // --- local / isOpening / lastFailedRef / pausedOutsideRoom

    @Test
    fun localOnlyForOwnRoom() {
        val player = ServiceRoomPlayer(state = { roomState("r1") }, livePosition = { null })

        val own = player.local("r1")
        assertEquals("a", own?.ref)
        assertEquals(4000, own?.positionMs)
        assertEquals(9000, own?.durationMs)
        assertEquals(true, own?.playing)
        assertNull(player.local("r2"))
    }

    @Test
    fun localIsNullForForeignMusic() {
        val player = ServiceRoomPlayer(state = { PlaybackState(current = a, context = "Любимые") }, livePosition = { null })
        assertNull(player.local("r1"))
        assertNull(ServiceRoomPlayer(state = { PlaybackState(current = a) }, livePosition = { null }).local("r1"))
    }

    @Test
    fun localTakesLivePositionWhenKnown() {
        val player = ServiceRoomPlayer(state = { roomState() }, livePosition = { 4321 })
        assertEquals(4321, player.local("r1")?.positionMs)
    }

    @Test
    fun stateFieldsAreMirrored() {
        val state = roomState().copy(isLoading = true, failedRef = "dead", pausedOutsideRoom = true)
        val player = ServiceRoomPlayer(state = { state })
        assertTrue(player.isOpening)
        assertEquals("dead", player.lastFailedRef)
        assertTrue(player.pausedOutsideRoom)
    }

    // --- open: сервис не поднят — команда ждёт, `RoomPlayback` не крутим по кругу

    @Test
    fun openWithoutServiceQueuesCommandAndReportsQueued() {
        var ensured = 0
        val player = ServiceRoomPlayer(state = { PlaybackState() }, ensureService = { ensured += 1 })

        val result = player.open(a, "r1")

        assertEquals(RoomOpen.Queued, result)
        assertEquals(1, ensured)
        assertEquals(1, queued)
    }

    @Test
    fun repeatedOpenOfSameTrackDoesNotDuplicateWaitingPlay() {
        val player = ServiceRoomPlayer(state = { PlaybackState() })

        player.open(a, "r1")
        player.open(a, "r1")
        player.open(a, "r1")

        assertEquals(1, queued)
    }

    @Test
    fun openOfAnotherTrackReplacesWaitingRoomPlay() {
        val b = Track(ref = "b", title = "B", artist = "X", durationMs = 1000)
        val player = ServiceRoomPlayer(state = { PlaybackState() })

        player.open(a, "r1")
        PlaybackCommands.seek(550) // чужая команда между ними остаётся
        player.open(b, "r1")

        assertEquals(2, queued) // seek + play(b); play(a) вытеснен
        player.open(b, "r1")
        assertEquals(2, queued)
    }

    @Test
    fun waitingRoomPlayIsRequeuedAfterOverflowEvictedIt() {
        val player = ServiceRoomPlayer(state = { PlaybackState() })
        player.open(a, "r1")
        repeat(8) { PlaybackCommands.seek(it.toLong()) } // MAX_WAITING = 8: самая старая (play) выброшена
        assertEquals(8, queued)

        player.open(a, "r1") // следующий шаг комнаты — play снова в очереди, а не потерян

        assertEquals(8, queued)
        assertEquals(RoomOpen.Queued, player.open(a, "r1"))
    }

    @Test
    fun roomPlayIsNotForwardedToPc() {
        var forwarded = 0
        PlaybackCommands.forwarder = object : PlaybackForwarder {
            override val isActive = true

            override fun forward(list: List<Track>, index: Int): Boolean {
                forwarded += 1
                return true
            }

            override fun forwardEnqueue(track: Track, next: Boolean) = false

            override fun forwardWave() = false
        }

        PlaybackCommands.play(listOf(a), 0, RoomContext.of("r1"))
        assertEquals(0, forwarded)
        assertEquals(1, queued)

        PlaybackCommands.play(listOf(a), 0, "Любимые")
        assertEquals(1, forwarded)
        assertEquals(1, queued)
    }

    @Test
    fun startNowIsFalseWithoutService() {
        assertFalse(PlaybackCommands.startNow(listOf(a), 0, RoomContext.of("r1")))
        assertNull(PlaybackCommands.livePositionMs())
    }

    @Test
    fun oldRoomControlsDoNotWaitForAServiceThatMayStartWithPersonalMusic() {
        val player = ServiceRoomPlayer(state = { roomState() })
        player.syncRate(1.03)
        player.seek(1000)
        player.resume()
        player.pauseForRoom()
        player.releaseRoomHold()
        player.stopRoom("r1", leaving = true)
        assertEquals(0, queued)
    }

    @Test
    fun clearAndCloseCancelOnlyTheirOwnWaitingPlay() {
        val player = ServiceRoomPlayer(state = { PlaybackState() })
        PlaybackCommands.seek(300)
        for (leaving in listOf(false, true)) {
            player.open(a, "r1")
            player.stopRoom("other", leaving)
            assertEquals(2, queued)
            player.stopRoom("r1", leaving)
            assertEquals(1, queued)
        }
        player.open(a, "r1")
        PlaybackCommands.forgetQueue()
        assertEquals(0, queued, "При выходе отзывается и отложенная перемотка личной очереди")
    }

    @Test
    fun signOutDiscardsPersonalCommandsWaitingForServiceStartup() {
        PlaybackCommands.play(listOf(a), context = "Любимые")
        PlaybackCommands.next()
        PlaybackCommands.seek(300)
        assertEquals(3, queued)
        PlaybackCommands.forgetQueue()
        assertEquals(0, queued, "Команды старого аккаунта не должны дождаться нового сервиса")
        PlaybackCommands.play(listOf(a), context = "Новый список")
        assertEquals(1, queued)
    }

    @Test
    fun signOutDiscardsPostedButNotYetQueuedActionsEvenAfterRelogin() {
        val posted = mutableListOf<() -> Unit>()
        PlaybackCommands.poster = { posted += it }
        PlaybackCommands.play(listOf(a), context = "Старый список")
        PlaybackCommands.forgetQueue()
        PlaybackCommands.adoptAccount()
        PlaybackCommands.next()
        // Выход и повторный вход обработались раньше старого запроса с фонового потока.
        posted[1]()
        posted[2]()
        posted[0]()
        posted[3]()
        assertEquals(1, queued, "Должна остаться только новая команда")
    }

    @Test
    fun delayedPlayCannotPassANewerPersonalChoiceOrAccountSwitch() {
        val player = ServiceRoomPlayer(state = { PlaybackState() })
        val delayed = mutableListOf<() -> Unit>()
        PlaybackCommands.poster = { delayed.add(it) }
        PlaybackCommands.onMain = { false }
        val first = player.generation
        player.open(a, "r1")
        PlaybackCommands.play(listOf(a), context = "Любимые")
        assertTrue(first.personal != player.generation.personal)
        delayed.removeAt(0).invoke()
        assertEquals(0, queued)
        delayed.removeAt(0).invoke()
        assertEquals(1, queued)
        player.open(a, "r1")
        PlaybackCommands.forgetQueue()
        PlaybackCommands.adoptAccount()
        assertTrue(first.account != player.generation.account)
        delayed.removeAt(0).invoke()
        assertEquals(1, queued)
    }

    @Test
    fun privateQueueReturnsOnlyOnceToSameAccountAndGeneration() {
        val room = ServiceRoom()
        val queue = RestoredQueue(List(255) { a }, (254 downTo 0).toList(), 36, 31_000,
            shuffle = true, repeat = RepeatMode.Off, context = "Любимые")
        room.remember("a", 1, queue)
        room.end() // очистка сбрасывает подстройку, но оставляет личную очередь до выхода
        assertEquals(queue, room.takePersonal("a", 1))
        assertNull(room.takePersonal("a", 1))
        room.remember("a", 1, queue)
        assertNull(room.takePersonal("b", 1))
        room.remember("a", 1, queue)
        assertNull(room.takePersonal("a", 2))
        room.remember("a", 1, queue)
        room.forget()
        assertNull(room.takePersonal("a", 1))
        room.remember("a", 1, queue.copy(context = RoomContext.of("r1")))
        assertNull(room.takePersonal("a", 1))
    }

    @Test
    fun returningFromRoomCannotTurnPrivatePlaybackIntoPublicPlayback() {
        val room = ServiceRoom()
        val queue = RestoredQueue(listOf(a, a), listOf(1, 0), 1, 501,
            shuffle = true, repeat = RepeatMode.All, context = "A")
        try {
            room.remember("a", 1, queue)
            privateListening.set(true)
            privateListening.set(false)
            val expected = queue.copy(visibilityMark = null)
            assertEquals(expected, room.takePersonal("a", 1))
            privateListening.set(true)
            room.remember("a", 1, expected)
            privateListening.set(false)
            assertEquals(expected, room.takePersonal("a", 1))
            assertNull(room.takePersonal("a", 1))
        } finally {
            privateListening.set(false)
        }
    }

    // --- правила «в комнате»

    @Test
    fun roomLabelReplacesServiceContext() {
        assertEquals("Любимые", PlaybackState(context = "Любимые").contextLabel)
        assertNull(PlaybackState().contextLabel)
        assertEquals("Комната", PlaybackState(context = RoomContext.of("r1")).contextLabel)
    }

    @Test
    fun repeatDoesNotWorkInRoom() {
        assertEquals(RepeatMode.Off, RoomRules.loop(RepeatMode.One, inRoom = true))
        assertEquals(RepeatMode.One, RoomRules.loop(RepeatMode.One, inRoom = false))
        assertEquals(RepeatMode.Off, RoomRules.loop(RepeatMode.All, inRoom = true))
    }

    @Test
    fun ownSoundDoesNotActInRoom() {
        val own = SoundState(rate = 1.5, pitch = 3.0, pitchLinked = true, eqEnabled = false)

        val inRoom = RoomSound.effective(own, inRoom = true, roomRate = null)
        assertEquals(1.0, inRoom.rate, 0.0)
        assertEquals(0.0, inRoom.pitch, 0.0)
        assertFalse(inRoom.pitchLinked)
        assertEquals(own.eqEnabled, inRoom.eqEnabled)

        val nudged = RoomSound.effective(own, inRoom = true, roomRate = 1.03f)
        assertEquals(1.03, nudged.rate, 1e-6)
    }

    @Test
    fun fixedPersonalTempoAndPitchRemainUntouchedThroughBothDriftDirections() {
        val personal = SoundState(rate = 0.75, pitch = -2.0, deckRate = 1.42, pitchLinked = true)
        for (rate in listOf(1.25f, 1.2875f, 1.2125f, 0.9f)) {
            val sound = RoomSound.effective(personal, inRoom = true, roomRate = rate)
            assertEquals(rate.toDouble(), sound.exactRate, 1e-6)
            assertEquals(0.0, sound.pitch)
            assertFalse(sound.pitchLinked)
            assertNull(sound.deckRate)
        }
        val own = RoomSound.effective(personal, inRoom = false, roomRate = 1.2125f)
        assertEquals(1.42, own.exactRate)
        assertEquals(0.75, own.rate)
        assertEquals(-2.0, own.pitch)
    }

    @Test
    fun ownSoundIsUntouchedOutsideRoom() {
        val own = SoundState(rate = 1.5, pitch = 3.0)
        assertEquals(own, RoomSound.effective(own, inRoom = false, roomRate = 1.03f))
    }

    // --- pausedOutsideRoom

    @Test
    fun userPauseInRoomSetsFlagAndPlayClearsIt() {
        val room = ServiceRoom()

        room.onPlayWanted(false, inRoom = true)
        assertTrue(room.pausedOutside)

        room.onPlayWanted(true, inRoom = true)
        assertFalse(room.pausedOutside)
    }

    @Test
    fun pauseOutsideRoomDoesNotSetFlag() {
        val room = ServiceRoom()
        room.onPlayWanted(false, inRoom = false)
        assertFalse(room.pausedOutside)
    }

    @Test
    fun roomOwnPauseDoesNotSetFlagAndClearsIt() {
        val room = ServiceRoom()
        room.onPlayWanted(false, inRoom = true)

        // пауза комнаты: колбэк плеера внутри не ставит флаг, а после неё он снят
        room.pauseForRoom { room.onPlayWanted(false, inRoom = true) }
        assertFalse(room.pausedOutside)

        room.pauseForRoom { room.onPlayWanted(false, inRoom = true) }
        assertFalse(room.pausedOutside)
    }

    @Test
    fun releaseClearsFlag() {
        val room = ServiceRoom()
        room.onPlayWanted(false, inRoom = true)
        room.release()
        assertFalse(room.pausedOutside)
    }

    @Test
    fun pauseForRoomFlagSurvivesFailure() {
        val room = ServiceRoom()
        runCatching { room.pauseForRoom { error("boom") } }

        // после сбоя собственная пауза комнаты не «залипла»: пауза пользователя снова ставит флаг
        room.onPlayWanted(false, inRoom = true)
        assertTrue(room.pausedOutside)
    }

    @Test
    fun roomRateChangesOnlyWhenDifferent() {
        val room = ServiceRoom()
        assertFalse(room.setRate(null))
        assertTrue(room.setRate(1.03f))
        assertFalse(room.setRate(1.03f))
        room.end()
        assertNull(room.rate)
    }
}
