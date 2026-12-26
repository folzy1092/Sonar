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
        override var sessionPositionMs = 12_000L
        override fun sessionCommand(command: RoomCommand) { received += command }
        override fun next() = sessionCommand(RoomCommand.Next)
        override fun previous() = sessionCommand(RoomCommand.Previous)
        override fun setWantPlay(play: Boolean) { loading += play }
        override fun reloadCurrent() = error("Нельзя запускать трек в обход комнаты")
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
        assertTrue(host.loading.isEmpty())
        assertTrue(calls.isEmpty())
        host.inRoom = false
        host.isLoading = true
        player.play()
        player.pause()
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
        assertEquals(listOf<RoomCommand>(RoomCommand.Seek(17_000), RoomCommand.Seek(0), RoomCommand.Seek(4_000)), host.received)
        assertTrue(calls.isEmpty())
        host.isLoading = false
        player.seekTo(5_000)
        assertEquals(listOf("seekTo"), calls)
    }
}
