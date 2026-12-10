package com.folzy.sonar.playback

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Таймер сна — порт `SleepOption` / `SleepPick` / `SleepTimer` из `ios/Sonar/Playback/PlayerExtras.swift`; выбор минут —
// зеркало ПК `player/sleep-core.ts`. **Менять в обоих местах: iOS, Android (и ПК для выбора минут).** Чистая логика без
// Android: время приходит числом (миллисекунды, `System.currentTimeMillis()`), поэтому гоняется в JVM-тесте. Запускает,
// гасит громкость и ставит на паузу `ServiceSleep` внутри `PlaybackService`; лист — `features/player/SleepTimerSheet.kt`.

private const val MS_IN_MINUTE = 60_000L

/** Что выбрали в листе таймера: через N минут или в конце трека. */
sealed interface SleepOption {
    data class Minutes(val n: Int) : SleepOption

    data object EndOfTrack : SleepOption
}

/** Выбор минут в листе: ползунок 5…180 с шагом 1 и пресеты, связанные с ним. */
object SleepPick {
    val PRESETS: List<Int> = listOf(15, 30, 45, 60, 90)
    const val MIN = 5
    const val MAX = 180
    const val FALLBACK = 30
    private const val SECONDS_IN_MINUTE = 60.0

    /** Минуты в пределах ползунка, целые; не число — [FALLBACK]. */
    fun clamp(minutes: Double): Int {
        if (!minutes.isFinite()) return FALLBACK
        return min(MAX.toDouble(), max(MIN.toDouble(), minutes)).roundToInt()
    }

    /** Какой пресет подсветить: ползунок стоит ровно на нём — он, иначе ни один. */
    fun preset(minutes: Int): Int? = minutes.takeIf { it in PRESETS }

    /** Когда встанет на паузу (мс с эпохи), если запустить в [nowMs]. */
    fun stopAtMs(nowMs: Long, minutes: Int): Long = nowMs + clamp(minutes.toDouble()) * MS_IN_MINUTE

    /** «Изменить» у идущего таймера: ползунок встаёт на остаток, округлённый вверх до минуты. */
    fun minutesFromLeft(seconds: Double): Int = clamp(ceil(max(0.0, seconds) / SECONDS_IN_MINUTE))
}

/**
 * Таймер сна: к концу громкость плавно уходит в ноль, потом пауза. Минуты — затухание последние 30 с, «конец трека» —
 * последние ≤ 12 с трека, и следующий не начинается (загружается на паузе).
 */
data class SleepTimer(val mode: Mode) {
    sealed interface Mode {
        /** Пауза в [atMs] (мс с эпохи). */
        data class Deadline(val atMs: Long) : Mode

        data object EndOfTrack : Mode
    }

    val isEndOfTrack: Boolean get() = mode == Mode.EndOfTrack

    /** Сколько секунд осталось (для подписи); «конец трека» — null. */
    fun remainingSeconds(nowMs: Long): Double? {
        val deadline = mode as? Mode.Deadline ?: return null
        return max(0L, deadline.atMs - nowMs) / MS_IN_SECOND
    }

    /** Время вышло — пора на паузу. «Конец трека» по часам не кончается. */
    fun isDue(nowMs: Long): Boolean = remainingSeconds(nowMs)?.let { it <= 0.0 } ?: false

    /**
     * Множитель громкости 0…1. Квадратичная кривая — на слух ровнее линейной. [positionSec] и [durationSec] нужны только
     * «концу трека»; длительность неизвестна (0) — громкость не трогаем.
     */
    fun factor(nowMs: Long, positionSec: Double, durationSec: Double): Double {
        val left: Double
        val span: Double
        when (mode) {
            is Mode.Deadline -> {
                left = (mode.atMs - nowMs) / MS_IN_SECOND
                span = FADE_SECONDS
            }
            Mode.EndOfTrack -> {
                if (durationSec <= 0) return 1.0
                left = durationSec - positionSec
                span = min(TRACK_FADE_SECONDS, durationSec / 3)
            }
        }
        if (span <= 0 || left >= span) return 1.0
        val t = max(0.0, left / span)
        return t * t
    }

    /** Громкость меняется прямо сейчас (или вот-вот начнёт) — сервис тикает чаще. */
    fun isFading(nowMs: Long, positionSec: Double, durationSec: Double): Boolean = when (mode) {
        is Mode.Deadline -> (mode.atMs - nowMs) / MS_IN_SECOND < FADE_SECONDS + 1
        Mode.EndOfTrack -> durationSec > 0 && durationSec - positionSec < TRACK_FADE_SECONDS + 1
    }

    companion object {
        const val FADE_SECONDS = 30.0
        const val TRACK_FADE_SECONDS = 12.0
        private const val MS_IN_SECOND = 1000.0
        private const val SECONDS_IN_HOUR = 3600
        private const val SECONDS_IN_MINUTE = 60

        /** Завести таймер по выбору в [nowMs]. */
        fun start(option: SleepOption, nowMs: Long): SleepTimer = when (option) {
            is SleepOption.Minutes -> SleepTimer(Mode.Deadline(nowMs + option.n * MS_IN_MINUTE))
            SleepOption.EndOfTrack -> SleepTimer(Mode.EndOfTrack)
        }

        /** «12:05» / «1:00:00» — сколько осталось. */
        fun label(seconds: Double): String {
            val total = ceil(max(0.0, seconds)).toInt()
            val h = total / SECONDS_IN_HOUR
            val m = total / SECONDS_IN_MINUTE % SECONDS_IN_MINUTE
            val s = total % SECONDS_IN_MINUTE
            return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(Locale.ROOT, "%d:%02d", m, s)
        }
    }
}
