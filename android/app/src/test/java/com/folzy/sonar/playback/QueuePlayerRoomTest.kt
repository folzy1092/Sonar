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
        override fun roomCommand(command: RoomCommand) { received += command }
        override fun next() = roomCommand(RoomCommand.Next)
        override fun previous() = roomCommand(RoomCommand.Previous)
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
}
