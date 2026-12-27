package com.folzy.sonar.playback

import android.content.Context
import android.os.PowerManager
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.folzy.sonar.core.rooms.RoomCommand

/** Что `QueuePlayer` берёт у сервиса: нашу очередь и загрузку текущего трека. Все вызовы — на главном потоке. */
internal interface QueueHost {
    val inRoom: Boolean
    val canSeek: Boolean
    val sessionPositionMs: Long
    fun sessionCommand(command: RoomCommand)

    /** Есть куда «вперёд» по нашей очереди. */
    val hasNext: Boolean

    /** В очереди есть трек (работает «назад»). */
    val hasQueue: Boolean

    /** Ссылка на поток текущего трека ещё разрешается: в ExoPlayer пока лежит прошлый трек. */
    val isLoading: Boolean

    /** Трек не открылся или очередь остановилась: текущий трек в очереди есть, а ExoPlayer — в `STATE_IDLE`. */
    val isStopped: Boolean

    fun next()

    fun previous()

    /** Во время загрузки «играть / пауза» — только желание: ExoPlayer не трогаем, его запустит сама загрузка. */
    fun setWantPlay(play: Boolean)

    /** Не оставлять отложенный запуск Mix после явной паузы из системы. */
    fun onUserPause()
    fun canStart(): Boolean = true

    /** Снять отложенный запуск и запомнить позицию выбранного вхождения. */
    fun stopCurrent()

    /** Открыть текущий трек заново (после остановки) и играть. */
    fun reloadCurrent()
}

/**
 * Плеер для сессии: «вперёд» / «назад» с уведомления, экрана блокировки и гарнитуры идут в нашу очередь, а не в
 * двухэлементный плейлист ExoPlayer. «Играть» / «пауза» / `prepare` во время загрузки и после остановки тоже идут в
 * сервис: у ExoPlayer в эти моменты лежит прошлый трек (или ничего), и его `play()` заиграл бы не то.
 */
internal class QueuePlayer(player: ExoPlayer, private val host: QueueHost) : ForwardingPlayer(player) {
    private val nextCommands = intArrayOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
    private val previousCommands = intArrayOf(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)

    override fun getAvailableCommands(): Player.Commands {
        val builder = super.getAvailableCommands().buildUpon()
        if (host.inRoom) builder.remove(Player.COMMAND_SET_SPEED_AND_PITCH)
        if (!host.canSeek) {
            builder.remove(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
                .remove(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_FORWARD)
                .remove(Player.COMMAND_SEEK_BACK)
        }
        nextCommands.forEach { builder.addIf(it, host.hasNext).removeIf(it, !host.hasNext) }
        previousCommands.forEach { builder.addIf(it, host.hasQueue).removeIf(it, !host.hasQueue) }
        return builder.build()
    }

    override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

    override fun hasNextMediaItem(): Boolean = host.hasNext

    override fun seekToNext() { if (com.folzy.sonar.SonarApp.buildPlaybackAllowed()) host.next() }

    override fun seekToNextMediaItem() = seekToNext()

    override fun seekToPrevious() { if (com.folzy.sonar.SonarApp.buildPlaybackAllowed()) host.previous() }

    override fun seekToPreviousMediaItem() = seekToPrevious()

    override fun play() = setPlayWhenReady(true)

    override fun pause() = setPlayWhenReady(false)

    override fun stop() {
        if (host.inRoom) host.sessionCommand(RoomCommand.SetPlaying(false)) else host.stopCurrent()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady && (!com.folzy.sonar.SonarApp.buildPlaybackAllowed() || !host.canStart())) return
        when {
            host.inRoom -> host.sessionCommand(RoomCommand.SetPlaying(playWhenReady))
            host.isLoading -> {
                if (!playWhenReady) host.onUserPause()
                host.setWantPlay(playWhenReady)
            }
            host.isStopped && playWhenReady -> host.reloadCurrent()
            // После передачи на B отложенная команда может попасть в прежнюю обёртку A.
            // Только сервис знает, какой дек сейчас управляет звуком и паузой.
            else -> host.sessionCommand(RoomCommand.SetPlaying(playWhenReady))
        }
    }

    // Пока сервис открывает следующую строку, текущий элемент ExoPlayer ещё старый.
    // Восстановленная очередь и вовсе не открыта. В обоих случаях секунду хранит сервис.
    override fun seekTo(positionMs: Long) {
        if (host.canSeek) host.sessionCommand(RoomCommand.Seek(positionMs.coerceAtLeast(0)))
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        // Соседний индекс декодера — техническая подгрузка. Очередью управляют next/previous.
        if (mediaItemIndex == currentMediaItemIndex) seekTo(positionMs)
    }

    override fun seekForward() = seekTo(host.sessionPositionMs + seekForwardIncrement)

    override fun seekBack() = seekTo(host.sessionPositionMs - seekBackIncrement)

    override fun seekToDefaultPosition() = seekTo(0)

    override fun seekToDefaultPosition(mediaItemIndex: Int) = seekTo(mediaItemIndex, 0)

    override fun setPlaybackSpeed(speed: Float) {
        if (!host.inRoom) super.setPlaybackSpeed(speed)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (!host.inRoom) super.setPlaybackParameters(playbackParameters)
    }

    // Выбор в машине (и любой другой `setMediaItems` контроллера извне) приходит без ссылок на поток: очередь уже построил сервис
    // в `AutoLibraryCallback.onSetMediaItems`, а ExoPlayer наполняет только `PlaybackService`. Эти вызовы глушим; `addMediaItems`
    // чужих контроллеров не доходят — `onAddMediaItems` сессии по умолчанию отказывает.
    override fun setMediaItem(mediaItem: MediaItem) = Unit

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) = Unit

    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) = Unit

    override fun setMediaItems(mediaItems: MutableList<MediaItem>) = Unit

    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) = Unit

    override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) = Unit

    override fun prepare() {
        if (!com.folzy.sonar.SonarApp.buildPlaybackAllowed()) return
        // prepare без play не запускает восстановленную очередь и не открывает старую ссылку.
        // Из IDLE сервис сам начнёт загрузку по явной команде play().
        if (!host.inRoom && !host.isLoading && !host.isStopped && host.canStart()) super.prepare()
    }
}

/**
 * Не даёт процессору уснуть, пока разрешается ссылка на трек. ExoPlayer держит свой wake lock только когда играет, а
 * на время загрузки мы его ставим на паузу — без этого при выключенном экране процессор засыпает посреди запроса.
 * Как `BackgroundHold` на iPhone (`PlaybackEngine.swift`). Сам снимается через [TIMEOUT_MS], если о нём забыли.
 */
internal class LoadWakeLock(context: Context) {
    private val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)
        .apply { setReferenceCounted(false) }

    /** Взять (или продлить, если уже взят). */
    fun acquire() = lock.acquire(TIMEOUT_MS)

    fun release() {
        if (lock.isHeld) lock.release()
    }

    companion object {
        private const val TAG = "sonar:load"
        const val TIMEOUT_MS = 60_000L
    }
}
