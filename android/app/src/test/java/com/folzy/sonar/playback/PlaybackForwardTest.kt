package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.WaveMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

// Пульт включён — команды плеера уходят на ПК и телефон молчит; пульта нет — команда идёт сервису, как раньше
// (сервис в JVM не поднять: смотрим, что команда встала в очередь ожидания запуска).

class PlaybackForwardTest {
    private class FakeForwarder(var active: Boolean) : PlaybackForwarder {
        val calls = mutableListOf<String>()
        override val isActive get() = active

        override fun forward(list: List<Track>, index: Int): Boolean {
            if (!active) return false
            calls += "play:${list.map { it.ref }}@$index"
            return true
        }

        override fun forwardEnqueue(track: Track, next: Boolean): Boolean {
            if (!active) return false
            calls += "enqueue:${track.ref}:$next"
            return true
        }

        override fun forwardWave(): Boolean {
            if (!active) return false
            calls += "wave"
            return true
        }
    }

    private val a = Track(ref = "a", title = "A", artist = "X", durationMs = 1000)
    private val b = Track(ref = "b", title = "B", artist = "X", durationMs = 1000)
    private var waitingBefore = 0
    private lateinit var originalPoster: (() -> Unit) -> Unit
    private lateinit var originalOnMain: () -> Boolean

    @Before
    fun setUp() {
        originalPoster = PlaybackCommands.poster
        originalOnMain = PlaybackCommands.onMain
        PlaybackCommands.poster = { it() }
        PlaybackCommands.onMain = { true }
        waitingBefore = PlaybackCommands.waitingCount
    }

    @After
    fun tearDown() {
        PlaybackCommands.forwarder = null
        PlaybackCommands.clearWaiting()
        PlaybackCommands.poster = originalPoster
        PlaybackCommands.onMain = originalOnMain
    }

    private val queuedForService get() = PlaybackCommands.waitingCount - waitingBefore

    @Test
    fun completeCapsuleTakesOneColdServiceSlotAndForwardsInOrderWhenRemote() {
        PlaybackCommands.clearWaiting()
        try {
            val tracks = (1..15).map { a.copy(ref = "sc:$it") }
            PlaybackCommands.forwarder = null
            PlaybackCommands.appendTracks(emptyList())
            assertEquals(0, PlaybackCommands.waitingCount)
            PlaybackCommands.appendTracks(tracks)
            assertEquals(1, PlaybackCommands.waitingCount)
            val pc = FakeForwarder(active = true).also { PlaybackCommands.forwarder = it }
            PlaybackCommands.appendTracks(tracks)
            assertEquals(tracks.map { "enqueue:${it.ref}:false" }, pc.calls)
            assertEquals(1, PlaybackCommands.waitingCount)
        } finally {
            PlaybackCommands.clearWaiting()
        }
    }

    @Test
    fun staleCoverCommandNeverWaitsForANewServiceUnlikeTheOrdinaryButton() {
        val pending = ArrayDeque<() -> Unit>()
        PlaybackCommands.poster = { pending.addLast(it) }
        PlaybackCommands.toggleIfCurrent(a.ref, PlaybackTimelineEpoch().current)
        assertEquals(1, pending.size)
        pending.removeFirst().invoke()
        assertEquals(0, queuedForService)

        PlaybackCommands.toggle()
        assertEquals(1, pending.size)
        pending.removeFirst().invoke()
        assertEquals(1, queuedForService)
    }

    @Test
    fun queueRowTapNeverWaitsForANewService() {
        val pending = ArrayDeque<() -> Unit>()
        PlaybackCommands.poster = { pending.addLast(it) }
        PlaybackCommands.jumpToQueueRow(1, PlaybackTimelineEpoch().current)
        assertEquals(1, pending.size)
        pending.removeFirst().invoke()
        assertEquals(0, queuedForService)
    }

    @Test
    fun playGoesToPcAndNotToService() {
        val pc = FakeForwarder(active = true).also { PlaybackCommands.forwarder = it }

        PlaybackCommands.play(listOf(a, b), 1)

        assertEquals(listOf("play:[a, b]@1"), pc.calls)
        assertEquals(0, queuedForService)
    }

    @Test
    fun playWithoutActiveRemoteGoesToService() {
        PlaybackCommands.forwarder = FakeForwarder(active = false)
        PlaybackCommands.play(listOf(a))
        assertEquals(1, queuedForService)

        PlaybackCommands.forwarder = null
        PlaybackCommands.play(listOf(a))
        assertEquals(2, queuedForService, "пульта нет (юнит-тест, приложение не поднято) — как раньше")
    }

    @Test
    fun enqueueGoesToPcWithNextFlag() {
        val pc = FakeForwarder(active = true).also { PlaybackCommands.forwarder = it }

        PlaybackCommands.playNext(a)
        PlaybackCommands.addToQueue(b)

        assertEquals(listOf("enqueue:a:true", "enqueue:b:false"), pc.calls)
        assertEquals(0, queuedForService)
    }

    @Test
    fun enqueueWithoutRemoteGoesToService() {
        PlaybackCommands.forwarder = FakeForwarder(active = false)

        PlaybackCommands.playNext(a)
        PlaybackCommands.addToQueue(b)

        assertEquals(2, queuedForService)
    }

    @Test
    fun myWaveGoesToPcButWaveByTrackStaysForTheService() {
        val pc = FakeForwarder(active = true).also { PlaybackCommands.forwarder = it }

        PlaybackCommands.startWave(null, WaveMode.Own)
        assertEquals(listOf("wave"), pc.calls)
        assertEquals(0, queuedForService)

        // «Волна по треку»: список собирает сервис (`WaveDriver`) и сам отправляет на ПК
        PlaybackCommands.startWave(a, WaveMode.Own)
        assertEquals(listOf("wave"), pc.calls)
        assertEquals(1, queuedForService)
    }

    @Test
    fun explicitPauseInvalidatesQueuedMixAndProvisionalLinkButNotANewerMix() {
        val pc = FakeForwarder(active = true).also { PlaybackCommands.forwarder = it }
        val pending = mutableListOf<() -> Unit>()
        val link = PlaybackCommands.intentGeneration
        PlaybackCommands.onMain = { false }
        PlaybackCommands.poster = { pending += it }
        PlaybackCommands.startWave(null, WaveMode.Own)
        PlaybackCommands.onMain = { true }
        PlaybackCommands.pauseRequested()
        pending.removeAt(0).invoke()
        assertTrue(pc.calls.isEmpty())
        assertTrue(PlaybackCommands.intentGeneration != link)
        PlaybackCommands.startWave(null, WaveMode.Own)
        assertEquals(listOf("wave"), pc.calls)
    }

    @Test
    fun offMainWaveForwardsOnlyThroughTheMainPoster() {
        val pc = FakeForwarder(active = true).also { PlaybackCommands.forwarder = it }
        val pending = mutableListOf<() -> Unit>()
        PlaybackCommands.onMain = { false }
        PlaybackCommands.poster = { pending += it }

        PlaybackCommands.startWave(null, WaveMode.Own)
        assertTrue(pc.calls.isEmpty())
        assertEquals(1, pending.size)
        PlaybackCommands.onMain = { true }
        pending.removeAt(0).invoke()

        assertEquals(listOf("wave"), pc.calls)
        assertTrue(pending.isEmpty())
        assertEquals(0, queuedForService)
    }

    @Test
    fun queueEditRevisionIsSynchronousButPlaybackControlsAreNotEdits() {
        val pending = mutableListOf<() -> Unit>()
        PlaybackCommands.poster = { pending += it }
        val before = PlaybackCommands.tempoQueueRevision()
        PlaybackCommands.seek(1_000)
        PlaybackCommands.pause()
        PlaybackCommands.setRepeat(RepeatMode.All)
        PlaybackCommands.setShuffle(true)
        assertEquals(before, PlaybackCommands.tempoQueueRevision())
        PlaybackCommands.playNext(a)
        PlaybackCommands.removeUpcoming(UpcomingRowTarget(1, 7L))
        assertEquals(before + 2, PlaybackCommands.tempoQueueRevision())
        assertEquals(6, pending.size) // ни одна команда ещё не дошла до сервиса
    }

    @Test
    fun recapIsSilentWhileRemoteIsActiveAndSaysSo() {
        val pc = FakeForwarder(active = true).also { PlaybackCommands.forwarder = it }
        assertFalse(PlaybackCommands.beginRecap(a, "Итоги"), "false — музыки итогов не будет, другие треки не пробуем")
        assertEquals(0, queuedForService)
        assertTrue(pc.calls.isEmpty())

        pc.active = false
        assertTrue(PlaybackCommands.beginRecap(a, "Итоги"))
        assertEquals(1, queuedForService)
    }
}
