package com.folzy.sonar.playback

import androidx.media3.exoplayer.ExoPlayer
import com.folzy.sonar.core.rooms.RoomCommand
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class QueuePlayerRoomTest {
    private class Host(override var inRoom: Boolean = true) : QueueHost {
        val received = mutableListOf<RoomCommand>()
        val loading = mutableListOf<Boolean>()
        override val canSeek = true
        override val hasNext = true
        override val hasQueue = true
        override var isLoading = true
        override var isStopped = false
        private val pending = PendingLoadTransport().apply { begin(false, 12_000) }
        override val sessionPositionMs: Long get() = pending.positionMs
        override fun sessionCommand(command: RoomCommand) {
            received += command
            if (command is RoomCommand.Seek) pending.seek(command.positionMs)
        }
        override fun next() = sessionCommand(RoomCommand.Next)
        override fun previous() = sessionCommand(RoomCommand.Previous)
        override fun setWantPlay(play: Boolean) { loading += play }
        var stopped = 0
        override fun stopCurrent() {
            stopped++
            onUserPause()
            if (isLoading) setWantPlay(false)
        }
        var userPauses = 0
        override fun onUserPause() { userPauses++ }
        val starts = mutableListOf<Boolean>()
        override fun reloadCurrent() { starts += true }
    }

    @Test
    fun lateHeadsetCommandsUseLiveTransportAfterHandoffAndNeverRestartA() {
        val host = Host(inRoom = false).apply { isLoading = false }
        val staleDecoder = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, _ -> error("Во время B вызван дек A: ${method.name}") } as ExoPlayer
        val oldWrapper = QueuePlayer(staleDecoder, host)
        oldWrapper.pause()
        oldWrapper.seekTo(3_100)
        oldWrapper.play()
        oldWrapper.setPlayWhenReady(false)
        oldWrapper.seekToNextMediaItem()
        oldWrapper.seekToPreviousMediaItem()
        assertEquals<List<RoomCommand>>(listOf(
            RoomCommand.SetPlaying(false), RoomCommand.Seek(3100), RoomCommand.SetPlaying(true),
            RoomCommand.SetPlaying(false), RoomCommand.Next, RoomCommand.Previous,
        ), host.received)
    }

    @Test
    fun mediaSessionUsesRoomEvenWhileLoadingAndNeverTouchesPlaybackDirectly() {
        val calls = mutableListOf<String>()
        val engine = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, _ -> calls += method.name; null } as ExoPlayer
        val host = Host()
        val player = QueuePlayer(engine, host)
        player.pause()
        player.play()
        player.seekTo(31_000)
        player.seekToNextMediaItem()
        player.seekToPrevious()
        host.isLoading = false
        player.prepare()
        player.setPlaybackSpeed(2f)
        player.setPlayWhenReady(false)
        assertEquals(
            listOf(
                RoomCommand.SetPlaying(false), RoomCommand.SetPlaying(true), RoomCommand.Seek(31_000),
                RoomCommand.Next, RoomCommand.Previous, RoomCommand.SetPlaying(false),
            ),
            host.received,
        )
        assertEquals(0, host.userPauses)
        assertTrue(host.loading.isEmpty())
        assertTrue(host.starts.isEmpty())
        assertTrue(calls.isEmpty())
        host.inRoom = false
        host.isLoading = true
        player.play()
        player.pause()
        assertEquals(1, host.userPauses)
        assertEquals(listOf(true, false), host.loading)
    }

    @Test
    fun systemStopCancelsPlaybackPendingInServiceAndDoesNotStopThePreviousDecoder() {
        val host = Host(inRoom = false)
        val calls = mutableListOf<String>()
        val engine = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, _ -> calls += method.name; null } as ExoPlayer
        val session = QueuePlayer(engine, host)
        session.play()
        session.stop()
        assertEquals(listOf(true, false), host.loading)
        assertEquals(1, host.stopped)
        assertTrue(calls.isEmpty())
        host.inRoom = true
        session.stop()
        assertEquals<List<RoomCommand>>(listOf(RoomCommand.SetPlaying(false)), host.received)
        assertEquals(1, host.stopped)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun systemSeekTargetsTheSelectedOccurrenceEvenIfTheDecoderStillHasItsPredecessor() {
        val host = Host(inRoom = false)
        val decoderSeeks = mutableListOf<String>()
        val engine = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getCurrentMediaItemIndex" -> 0
                "getSeekForwardIncrement", "getSeekBackIncrement" -> 5_000L
                "getCurrentPosition" -> 110_000L
                else -> { decoderSeeks += method.name; null }
            }
        } as ExoPlayer
        val player = QueuePlayer(engine, host)
        player.seekTo(19_000)
        player.seekForward()
        player.seekBack()
        player.seekTo(0, 7_000)
        player.seekTo(1, 66_000) // подгрузка внутри Media3 не является текущим вхождением
        player.seekToDefaultPosition()
        assertEquals<List<RoomCommand>>(
            listOf(19_000L, 24_000L, 19_000L, 7_000L, 0L).map { RoomCommand.Seek(it) },
            host.received,
        )
        assertTrue(decoderSeeks.isEmpty(), "Изменён старый дек: $decoderSeeks")
    }

    @Test
    fun mediaSessionPrepareDoesNotPlayRestoredQueueWithoutAPlayCommand() {
        val host = Host(inRoom = false).apply { isLoading = false; isStopped = true }
        val engine = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, _ -> error("В старый дек ушла команда ${method.name}") } as ExoPlayer
        val player = QueuePlayer(engine, host)
        player.prepare()
        assertTrue(host.starts.isEmpty())
        player.play()
        assertEquals(listOf(true), host.starts)
        host.isLoading = true
        player.play()
        player.pause()
        assertEquals(1, host.userPauses)
        assertEquals(listOf(true, false), host.loading)
    }

    @Test
    fun sessionSeekDuringLoadAndRestoreDoesNotMoveThePreviousItem() {
        val calls = mutableListOf<String>()
        val engine = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, _ -> calls += method.name; null } as ExoPlayer
        val host = Host(inRoom = false)
        val player = QueuePlayer(engine, host)
        player.seekTo(31_000)
        host.isLoading = false
        host.isStopped = true
        player.seekTo(49_000)
        player.seekToDefaultPosition()
        assertEquals(listOf<RoomCommand>(RoomCommand.Seek(31_000), RoomCommand.Seek(49_000), RoomCommand.Seek(0)), host.received)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun relativeAndIndexedSeekUsePendingPositionUntilDecoderOpens() {
        val calls = mutableListOf<String>()
        val engine = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getSeekForwardIncrement" -> 5_000L
                "getSeekBackIncrement" -> 15_000L
                "getCurrentMediaItemIndex" -> 0
                else -> { calls += method.name; null }
            }
        } as ExoPlayer
        val host = Host(inRoom = false)
        val player = QueuePlayer(engine, host)
        player.seekForward()
        player.seekBack()
        player.seekTo(1, 9_000)
        player.seekTo(0, 4_000)
        assertEquals(listOf<RoomCommand>(RoomCommand.Seek(17_000), RoomCommand.Seek(2_000), RoomCommand.Seek(4_000)), host.received)
        assertTrue(calls.isEmpty())
        host.isLoading = false
        player.seekTo(5_000)
        assertEquals(RoomCommand.Seek(5_000), host.received.last())
        assertTrue(calls.isEmpty())
    }
}
