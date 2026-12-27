package com.folzy.sonar.core.importer

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.folzy.sonar.SonarApp
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.blend.BlendPlayerDeck
import com.folzy.sonar.playback.blend.ServiceDecks
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Только офлайн-стенд. Не очищает снимок и не подменяет очередь синтетической вне теста. */
internal suspend fun checkTransport(context: Context, restoreOnly: Boolean, fallback: Boolean): String = withContext(Dispatchers.Main) {
    val state = PlaybackService.state
    suspend fun until(timeout: Long = 8_000, test: () -> Boolean) = withTimeout(timeout) {
        while (!test()) delay(80)
    }
    until { state.value.fromSnapshot && state.value.current != null }
    val before = state.value
    val service = checkNotNull(PlaybackCommands.handoffService())
    check(SonarApp.offline.isOn && SonarApp.account.user == null)
    check(before.queue.all { it.ref.matches(Regex("sc:(studio|set)[0-9]+")) })
    val current = checkNotNull(before.current)
    val seconds = before.positionMs
    delay(1_500)
    check(!state.value.isPlaying && !service.exo.playWhenReady && !service.exo.isPlaying)
    check(state.value.positionMs == seconds && state.value.queue == before.queue && state.value.pos == before.pos)
    if (restoreOnly) {
        // Проверяем открытие часов перемотки до подготовки декодера. Возвращаем исходную секунду.
        val target = if (seconds < 1000L) 1500L else seconds - 1000L
        PlaybackCommands.seek(target)
        until { state.value.positionMs == target && !state.value.isPlaying }
        PlaybackCommands.seek(seconds)
        until { state.value.positionMs == seconds && !service.exo.playWhenReady }
        return@withContext "restored exit=${before.restoredAfter} pos=${before.pos}/${before.queue.size} ms=$seconds paused seek"
    }

    val next = before.queue.getOrNull(before.pos + 1) ?: error("B")
    check(current.durationMs >= 60_000 && next.durationMs >= 60_000 && next.title != current.title)
    val notices = context.getSystemService(NotificationManager::class.java)
    @Suppress("DEPRECATION")
    fun tokens() = notices.activeNotifications.mapNotNull {
        it.notification.extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
    }

    PlaybackCommands.toggle()
    try {
        until(15_000) { service.exo.isPlaying && tokens().size == 1 }
        val first = service.exo
        val token = tokens().single()
        val system = MediaController(context, token)
        check(system.packageName == context.packageName)
        fun button(code: Int) {
            check(system.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            check(system.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, code)))
        }
        fun synchronizedWith(title: String): Boolean {
            val meta = system.metadata ?: return false
            val clock = system.playbackState ?: return false
            val actual = service.exo
            val elapsed = (SystemClock.elapsedRealtime() - clock.lastPositionUpdateTime).coerceAtLeast(0)
            val position = clock.position + (elapsed * clock.playbackSpeed).toLong()
            return tokens() == listOf(token) && meta.getString(MediaMetadata.METADATA_KEY_TITLE) == title &&
                abs(meta.getLong(MediaMetadata.METADATA_KEY_DURATION) - actual.duration) < 500 &&
                actual.isPlaying && clock.state == PlaybackState.STATE_PLAYING &&
                abs(clock.playbackSpeed - actual.playbackParameters.speed) < 0.01f &&
                abs(position - actual.currentPosition) < 750
        }
        until { synchronizedWith(current.title) }
        val target = service.exo.duration - 45_000
        system.transportControls.seekTo(target)
        until { abs(first.currentPosition - target) < 2000 && synchronizedWith(current.title) }
        val route = if (fallback) {
            val probe = DelayedStandby(service, current.ref, next.ref)
            try {
                until(75_000) { probe.sawFailureWhileAPlayed() }
                until(30_000) { state.value.current?.ref == next.ref && synchronizedWith(next.title) }
                check(service.exo === first)
                probe.result()
            } finally {
                probe.detach()
            }
        } else {
            until(75_000) { state.value.current?.ref == next.ref }
            check(service.exo !== first)
            "deck changed"
        }
        check(service === PlaybackCommands.handoffService())
        until { synchronizedWith(next.title) }
        val transfer = service.exo.currentPosition
        button(KeyEvent.KEYCODE_MEDIA_PAUSE)
        until { !service.exo.playWhenReady && !first.isPlaying && system.playbackState?.state == PlaybackState.STATE_PAUSED }
        system.transportControls.seekTo(12_000L)
        until { abs(service.exo.currentPosition - 12_000L) < 200 && abs((system.playbackState?.position ?: 0) - 12_000L) < 200 }
        button(KeyEvent.KEYCODE_MEDIA_PLAY)
        until { synchronizedWith(next.title) && service.exo.currentPosition > 12_500L }
        button(KeyEvent.KEYCODE_MEDIA_PAUSE)
        until { !service.exo.isPlaying && !first.isPlaying && system.playbackState?.state == PlaybackState.STATE_PAUSED }
        check(state.value.current?.ref == next.ref && state.value.pos == before.pos + 1 && tokens() == listOf(token))
        "A->B transfer=${transfer}ms one notification and session token, $route, metadata/duration/rate/clock, seek A+B, pause/play/pause"
    } finally {
        if (service.exo.playWhenReady) service.pauseByUser()
        service.flushSnapshot()
    }
}

/**
 * Только в тестовом APK задерживаем поток декодирования B на 1,1 с при его первом запуске.
 * Не блокируем главный поток, воспроизведение A и таймер ожидания вывода второго дека.
 */
@OptIn(UnstableApi::class)
private class DelayedStandby(service: PlaybackService, val from: String, val to: String) {
    // Закрытый второй плеер нужен только стенду. Не добавляем в сервис команды управления им.
    private val decks = PlaybackService::class.java.getDeclaredField("decks")
        .apply { isAccessible = true }.get(service) as ServiceDecks
    private val first: ExoPlayer = service.exo
    private val second = (decks.standby as BlendPlayerDeck).exo
    private var launches = 0
    private var ended = false
    private var startMs: Long? = null
    private var opens = 0
    private val observeFirst = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) ended = true
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mediaItem?.mediaId != to) return
            opens++
            startMs = first.currentPosition
        }
    }
    private val delaySecond = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady || second.currentMediaItem?.mediaId != to || ++launches != 1) return
            check(Handler(second.playbackLooper).postAtFrontOfQueue { SystemClock.sleep(1_100) })
            second.seekTo(500L)
        }
    }

    init {
        check(second.playbackLooper !== first.playbackLooper && second.playbackLooper !== first.applicationLooper)
        first.addListener(observeFirst)
        second.addListener(delaySecond)
    }

    fun sawFailureWhileAPlayed(): Boolean = launches == 1 && decks.blend.failedOutputFor(from, to) &&
        first.currentMediaItem?.mediaId == from && first.isPlaying && !second.playWhenReady

    fun result(): String {
        check(ended && opens == 1 && startMs == 0L && launches == 1 && !second.playWhenReady) {
            "ended=$ended opens=$opens startMs=$startMs launches=$launches"
        }
        return "B delayed 1100ms, A EOF, same deck B from 0ms"
    }

    fun detach() {
        first.removeListener(observeFirst)
        second.removeListener(delaySecond)
    }
}
