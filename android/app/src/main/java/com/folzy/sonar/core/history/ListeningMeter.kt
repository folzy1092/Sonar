package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.QueueMath

// Что считать прослушиванием и сменой трека для истории — порт `listened(at:)` и `finishPlay(skipped:)` из
// `ios/Sonar/Playback/PlaybackEngine.swift` (раздел «История и сигналы»). **Менять в обоих местах: iOS и Android.**
// Чистая логика без плеера: сервис зовёт [ListeningMeter.tick] с позицией и [ListeningMeter.finish] при смене трека.

/** Трек, который доиграл или сменили, и сколько реально прослушано (мс). */
data class EndedListening(val track: Track, val listenedMs: Int)

/**
 * Копит реально прослушанное (перемотка не считается) и говорит, когда прослушивание засчитано — порог
 * `QueueMath.countsAsPlay`: min(30 с, половины трека). Трек определяется по ref: сменился без `finish` — счёт заново.
 */
class ListeningMeter {
    private var ref: String? = null
    private var track: Track? = null
    private var listenedMs = 0L
    private var lastPositionMs: Long? = null
    private var counted = false
    private val intervals = mutableListOf<PlaySpan>()
    private var previousWall: Long? = null
    internal fun spans(): List<PlaySpan>? = if (counted) intervals.toList() else null

    /**
     * Очередной тик плеера: [track] играет, позиция [positionMs]. Приращение меньше 2 с и больше нуля — иначе это перемотка
     * (или пауза). [durationHintMs] — длительность от плеера, если у трека своей нет. true — порог только что пройден
     * (`record` в историю), один раз на трек.
     */
    fun tick(track: Track, positionMs: Long, playing: Boolean, durationHintMs: Long = 0, now: Long = 0): Boolean {
        if (track.ref != ref) {
            reset()
            ref = track.ref
            this.track = track
        }
        val wall = previousWall
        previousWall = if (playing) now else null
        val last = lastPositionMs
        lastPositionMs = positionMs
        if (!playing || last == null) return false
        val delta = positionMs - last
        if (delta <= 0 || delta >= MAX_TICK_GAP_MS) return false
        // Время позиции нужно для засчитывания, календарное время — для пересечений дек.
        // После простоя тикера не записываем паузу как музыку.
        if (wall != null && now > wall) {
            val start = if (now - wall < MAX_TICK_GAP_MS) wall else now - minOf(delta, 500L)
            val prior = intervals.lastOrNull()
            if (prior != null && prior.end == start) intervals[intervals.lastIndex] = prior.copy(end = now)
            else intervals.add(PlaySpan(start, now))
        }
        listenedMs += delta
        if (counted) return false
        val duration = if (track.durationMs > 0) track.durationMs else durationHintMs.toInt()
        if (!QueueMath.countsAsPlay(listenedMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), duration)) return false
        counted = true
        return true
    }

    /**
     * Трек уже играет [listenedMs] (дек сведения доиграл до промоута): счёт идёт от них, а не с нуля; [positionMs] — где он
     * сейчас, чтобы первый тик не принял скачок за перемотку. true — порог пройден уже здесь (`record` в историю), один раз:
     * следующие тики с тем же ref его не повторят. Порт `self.listenedMs = listenedMs` из `promote` (`PlaybackEngine.swift`).
     */
    fun begin(track: Track, listenedMs: Long, positionMs: Long, durationHintMs: Long = 0, now: Long = 0): Boolean {
        reset()
        previousWall = now
        if (listenedMs > 0 && now >= listenedMs) intervals.add(PlaySpan(now - listenedMs, now))
        ref = track.ref
        this.track = track
        this.listenedMs = listenedMs.coerceAtLeast(0)
        lastPositionMs = positionMs
        val duration = if (track.durationMs > 0) track.durationMs else durationHintMs.toInt()
        counted = QueueMath.countsAsPlay(this.listenedMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), duration)
        return counted
    }

    /** Трек сменился: что он наиграл. null — ничего не слушали (`listenedMs == 0`). Счёт обнуляется в любом случае. */
    fun finish(): EndedListening? {
        val done = track?.let { EndedListening(it, listenedMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
        reset()
        return done?.takeIf { it.listenedMs > 0 }
    }

    fun reset() {
        intervals.clear()
        previousWall = null
        ref = null
        track = null
        listenedMs = 0
        lastPositionMs = null
        counted = false
    }

    companion object {
        /** Тик плеера идёт раз в полсекунды; скачок от 2 с — перемотка, в прослушанное не идёт. */
        const val MAX_TICK_GAP_MS = 2_000L
    }
}

/**
 * Связка плеера с историей: [ListeningMeter] + [PlayHistory]. Сервис зовёт [tick] на каждом тике и [end] — до смены
 * текущего трека. [isLiked] / [isDisliked] нужны оценке исхода (лайк и 👎 меняют её для волны).
 */
class ListeningRecorder(
    private val history: PlayHistory,
    private val isLiked: (Track) -> Boolean,
    private val isDisliked: (String) -> Boolean,
    private val meter: ListeningMeter = ListeningMeter(),
) {
    private var ref: String? = null
    private var owner: PlayHistory.Owner? = null

    fun tick(track: Track, positionMs: Long, playing: Boolean, durationHintMs: Long = 0) {
        if (track.ref != ref) {
            ref = track.ref
            owner = history.owner()
        }
        val session = owner ?: return
        if (session != history.owner()) return
        if (meter.tick(track, positionMs, playing, durationHintMs, history.now())) {
            history.recordFor(session, track, meter.spans().orEmpty())
        }
    }

    /** Новый текущий трек уже наиграл [listenedMs] (сведение): счёт продолжается, порог пройден — запись в историю. */
    fun begin(track: Track, listenedMs: Long, positionMs: Long, durationHintMs: Long = 0) {
        val session = history.owner()
        owner = session
        ref = track.ref
        if (meter.begin(track, listenedMs, positionMs, durationHintMs, history.now())) {
            history.recordFor(session, track, meter.spans().orEmpty())
        }
    }

    /**
     * Трек сменился ([manualSkip] — пользователь сам перешёл). Пишет дослушанный / пропуск; вернёт полную оценку исхода для
     * волны, null — ничего не слушали.
     */
    fun end(manualSkip: Boolean): Double? = endWithListened(manualSkip)?.reward

    /** Ошибка транспорта не является оценкой. Повтор того же ref начинает новый замер. */
    fun discardFailure() {
        ref = null
        owner = null
        meter.reset()
    }

    /** То же, что [end], и сколько реально прослушано, мс (для суточной сводки Sonar Mix — исход трека). */
    fun endWithListened(manualSkip: Boolean): EndedReward? {
        val session = owner
        ref = null
        owner = null
        val spans = meter.spans()
        val done = meter.finish() ?: return null
        if (session == null || session != history.owner()) return null
        val reward = history.endFor(session, done.track, done.listenedMs, manualSkip,
            liked = isLiked(done.track), disliked = isDisliked(done.track.ref), spans = spans) ?: return null
        return EndedReward(reward, done.listenedMs)
    }
}

/** Оценка исхода трека для волны и сколько он наиграл, мс. */
data class EndedReward(val reward: Double, val listenedMs: Int)
