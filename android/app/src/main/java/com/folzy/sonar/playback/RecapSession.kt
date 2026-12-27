package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track

// Музыка итогов в плеере — порт `beginRecap` / `playRecap` / `setRecapGain` / `endRecap` из `PlaybackEngine` iPhone
// (`ios/Sonar/Playback/PlaybackEngine.swift`), менять в обоих местах. Включает один трек итогов поверх того, что играло,
// и по `end` возвращает прежнюю очередь на паузе, с той же секунды. Историю и «сейчас играет» трек итогов не пишет
// (`PlaybackState.isRecap`), волну в это время не дополняет. Плавный вход и затухание ведёт приложение
// (`features/stats/RecapMusicSession.kt`), здесь только множитель громкости. Всё — на главном потоке сервиса.

/** Очередь плеера целиком — чтобы вернуть после итогов. [positionMs] — секунда текущего трека. */
internal data class RecapSnapshot(
    val tracks: List<Track>,
    val order: List<Int>,
    val pos: Int,
    val context: String?,
    val repeat: RepeatMode,
    val shuffle: Boolean,
    val positionMs: Long,
    val origins: QueueOrigins = QueueOrigins(),
    val visibilityMark: Long? = privateListening.mark(),
) {
    /** Что-то играло (есть текущий трек). */
    val hasCurrent: Boolean get() = order.getOrNull(pos)?.let { it in tracks.indices } == true
}

/** Что сессии итогов нужно от плеера (реализует `PlaybackService`). */
internal interface RecapHost {
    /** Очередь сейчас (пустая — `hasCurrent == false`). */
    fun capture(): RecapSnapshot

    /** Поставить очередь [snapshot] и открыть её текущий трек с [RecapSnapshot.positionMs]; [autoplay] — сразу играть. */
    fun load(snapshot: RecapSnapshot, autoplay: Boolean)

    /** Множитель громкости плеера 0…1. */
    fun setVolume(volume: Float)

    fun pause()

    /** Закрыть прослушивание текущего трека (история, оценка волне) — до того, как его место займут итоги. */
    fun endListening()
}

internal class RecapSession(private val host: RecapHost) {
    /** Играет очередь итогов (один трек №1 периода). */
    var isActive = false
        private set

    /** Прежняя очередь запомнена и ждёт возврата (двойной вызов, закрыть-открыть итоги — снимок остаётся первый). */
    private var holding = false
    private var before: RecapSnapshot? = null

    /** Запомнить, что играло, и включить [track] одним треком с нулевой громкостью (дальше — [setGain]). */
    fun begin(track: Track, title: String) {
        val now = host.capture()
        if (!holding) {
            holding = true
            before = if (isActive) null else now.takeIf { it.hasCurrent }
        }
        if (!isActive) host.endListening()
        isActive = true
        host.setVolume(0f)
        host.load(RecapSnapshot(listOf(track), listOf(0), 0, title, now.repeat, now.shuffle, 0), autoplay = true)
    }

    /** Множитель громкости итогов; вне итогов (включили своё) — не трогаем. */
    fun setGain(gain: Float) {
        if (isActive) host.setVolume(gain.coerceIn(0f, 1f))
    }

    /** Пока шли итоги, пользователь включил своё: итоги закончились без возврата, громкость — полная. */
    fun takenOver() {
        before = null
        holding = false
        if (!isActive) return
        isActive = false
        host.setVolume(1f)
    }

    /** Итоги закрыли: вернуть прежнюю очередь на паузе; ничего не играло — пауза. Включили своё — не трогаем. */
    fun end() {
        val saved = before
        before = null
        holding = false
        host.setVolume(1f)
        if (!isActive) return
        isActive = false
        if (saved == null) host.pause() else host.load(saved, autoplay = false)
    }
}
