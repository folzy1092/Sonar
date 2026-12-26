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
        override val isStopped = true
        private val pending = PendingLoadTransport()
        override val positionMs: Long get() = pending.positionMs
        override fun transport(command: RoomCommand) {
            received += command
            if (command is RoomCommand.Seek) pending.seek(command.positionMs)
        }
        override fun next() = transport(RoomCommand.Next)
        override fun previous() = transport(RoomCommand.Previous)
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
        val host = Host(inRoom = false).apply { isLoading = false }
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
}
