package com.folzy.sonar.features.player

import com.folzy.sonar.core.lyrics.LyricLine
import com.folzy.sonar.core.lyrics.Lyrics
import com.folzy.sonar.core.lyrics.LyricsClock
import com.folzy.sonar.core.lyrics.LyricsPlaybackClock
import com.folzy.sonar.playback.SoundMath
import com.folzy.sonar.playback.PlaybackState
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

// Логика текста песни без Compose (под JVM-тест) — порт `LyricsView.swift` и `LyricsMenuSheet.swift` iPhone
// (`ios/Sonar/Features/Player/`) с видом по умолчанию (стиль «Размытие», анимация «Обычная», по словам, размер L) и
// `LyricsMotion.lineOpacity` / `lineLook`. **Менять в обоих местах: ПК, iOS, Android** — прозрачность строк, закраску
// слов, возврат после ручной прокрутки, сдвиг после тапа по строке (+0.01 с).
// Не перенесено: стили и анимации текста кроме значений по умолчанию, перевод, транслитерация, карточка со строками.

/** Вид строки: прозрачность, масштаб и размытие (радиус, dp). */
data class LyricsLineLook(val alpha: Float, val scale: Float, val blur: Float)

/** Слово текущей строки и прозрачность, с которой оно закрашено (приглушённое 0.38 → 1). */
data class KaraokeWord(val text: String, val alpha: Float)

/** Что плеер сообщил тексту: позиция и длина (мс), играет ли, скорость. Часам текста нужны только они. */
data class LyricsPlayerSnapshot(
    val positionMs: Long, val durationMs: Long, val playing: Boolean, val rate: Double, val seekRevision: Long,
)

/** До готовности декодера время — последнее намерение перемотки. При передаче B берём её живую
 * позицию, поскольку к моменту появления текста опубликованное значение уже могло устареть. */
internal fun PlaybackState.lyricSample(rate: Double, livePosition: () -> Long?): LyricsPlayerSnapshot {
    val running = isPlaying && !fromSnapshot && !isLoading && !waitingForAudio && !audioSuppressed
    val position = if (running) livePosition() ?: positionMs else positionMs
    return LyricsPlayerSnapshot(position, durationMs, running, rate, lyricsSeekRevision)
}

object LyricsPaneLogic {
    /** Партия размечена поставщиком. Направление письма саму сторону партии не определяет. */
    fun reply(line: LyricLine): Boolean = line.agent == "v2" || line.isBackground && line.agent != "v1"

    /** Обычная ширина сохраняет прежние 32 sp. Пользовательский масштаб применит сам Text. */
    fun fontSize(contentWidthDp: Float): Float = when {
        contentWidthDp < 310f -> (FONT_SP * contentWidthDp / 310f).coerceAtLeast(25f)
        contentWidthDp > 520f -> (FONT_SP + (contentWidthDp - 520f) / 34f).coerceAtMost(38f)
        else -> FONT_SP
    }

    fun firstVisible(lyrics: Lyrics, positionSec: Double, offsetSec: Double): Int {
        val active = activeLine(lyrics, positionSec, offsetSec) ?: return 0
        return listIndex(active, LyricsClock.hasIntro(lyrics.lines))
    }

    /** Текущая строка встаёт на 32 % высоты экрана текста (`LyricsMotion.anchor`). */
    const val ANCHOR = 0.32f

    /** Тап по строке перематывает чуть за её начало — иначе часы могут остаться в предыдущей строке. */
    const val SEEK_NUDGE_SEC = 0.01

    /** Линейка сдвига — ±2 с, шаг 10 мс; кнопки ± — на среднее деление (100 мс), как действие «Изменить» на iPhone. */
    const val OFFSET_RANGE = 2.0
    const val OFFSET_RULER_STEP = 0.01
    const val OFFSET_BUTTON_STEP = 0.1

    /** Размер текста L (32 pt на iPhone). */
    const val FONT_SP = 32f

    private const val MS = 1000.0
    private const val CURRENT_SCALE = 1.05f
    private const val MIN_SCALE = 0.82f
    private const val SCALE_STEP = 0.05f
    private const val BLUR_STEP = 2.5f
    private const val BLUR_MAX = 7f
    private const val UNSYNCED_ALPHA = 0.85f
    private const val WORD_BASE_ALPHA = 0.38f

    /** Сдвиг строк по списку: сверху может стоять «• • •» вступления. */
    fun listIndex(lineIndex: Int, hasIntro: Boolean): Int = lineIndex + if (hasIntro) 1 else 0

    /** Текущая строка с учётом сдвига; у обычного текста (без времени) её нет. */
    fun activeLine(lyrics: Lyrics, positionSec: Double, offsetSec: Double): Int? {
        if (!lyrics.synced) return null
        val index = LyricsClock.activeLine(lyrics.lines, positionSec + offsetSec) ?: return null
        val row = lyrics.lines[index]
        if (!marked(row)) return index
        var first = index
        while (first > 0 && samePartTime(lyrics.lines[first - 1], row)) first--
        return first
    }

    fun samePartTime(line: LyricLine, active: LyricLine): Boolean =
        line.start == active.start && marked(line) && marked(active)

    private fun marked(line: LyricLine) = !line.isPause &&
        (line.agent == "v1" || line.agent == "v2" || line.isBackground)

    /** Индекс строки минус индекс текущей; до первой строки считается от неё; у обычного текста — 0. */
    fun delta(index: Int, active: Int?, synced: Boolean): Int = when {
        active != null -> index - active
        synced -> index + 1
        else -> 0
    }

    /** Куда перемотать по тапу на строку: позиция такая, чтобы с учётом сдвига часы текста встали на начало строки. */
    fun seekTargetMs(line: LyricLine, offsetSec: Double): Long =
        max(0.0, (line.start - offsetSec + SEEK_NUDGE_SEC) * MS).roundToLong()

    /** Прозрачность: текущая 1, следующая 0.58, прошлая 0.42, дальше — тише (`LyricsMotion.lineOpacity`). */
    fun lineAlpha(delta: Int, synced: Boolean): Float {
        if (!synced) return UNSYNCED_ALPHA
        val d = abs(delta)
        return when {
            delta == 0 -> 1f
            delta == -1 -> 0.42f
            delta < 0 -> max(0.16f, 0.3f - 0.07f * (d - 2))
            delta == 1 -> 0.58f
            delta == 2 -> 0.4f
            else -> max(0.18f, 0.28f - 0.05f * (delta - 3))
        }
    }

    /** Стиль «Размытие»: текущая крупнее, остальные мельче и размыты по расстоянию. Обычный текст — без эффектов. */
    fun lineLook(delta: Int, synced: Boolean): LyricsLineLook {
        val alpha = lineAlpha(delta, synced)
        if (!synced) return LyricsLineLook(alpha, 1f, 0f)
        val d = abs(delta)
        return if (delta == 0) {
            LyricsLineLook(alpha, CURRENT_SCALE, 0f)
        } else {
            LyricsLineLook(alpha, max(MIN_SCALE, 1f - SCALE_STEP * d), min(BLUR_STEP * d, BLUR_MAX))
        }
    }

    /**
     * Слова текущей строки с прозрачностью закраски. Нет пословного времени в тексте — слова строятся по длине строки
     * (`synthWords`), закраска идёт по длительности строки.
     */
    fun karaoke(line: LyricLine, time: Double, wordSynced: Boolean): List<KaraokeWord> {
        val words = if (wordSynced) LyricsClock.wordsOf(line) else LyricsClock.synthWords(line)
        return words.mapIndexed { i, word ->
            val progress = LyricsClock.progress(word.start, word.duration, time).toFloat()
            val text = if (word.spaceAfter && i < words.size - 1) word.text + " " else word.text
            KaraokeWord(text, WORD_BASE_ALPHA + (1f - WORD_BASE_ALPHA) * progress)
        }
    }

    /** «+250», «−1000», «0» — миллисекунды без единицы (единицу «мс» подписывает экран). */
    fun offsetLabel(seconds: Double): String {
        val ms = LyricsClock.offsetToMs(seconds)
        return when {
            ms == 0 -> "0"
            ms > 0 -> "+$ms"
            else -> "−${-ms}"
        }
    }

    /** Подпись длинного деления линейки: целые секунды («0», «+1», «−2»); единицу «с» добавляет экран. */
    fun rulerSecondsLabel(seconds: Double): String {
        val s = SoundMath.roundHalfAway(seconds).toInt()
        return when {
            s == 0 -> "0"
            s > 0 -> "+$s"
            else -> "−${-s}"
        }
    }

    /** Кнопка − / +: на [direction] шагов по 100 мс, не дальше ±2 с (как линейка). */
    fun nudgedOffset(current: Double, direction: Int): Double {
        val next = current + direction * OFFSET_BUTTON_STEP
        return LyricsClock.clampOffset(next.coerceIn(-OFFSET_RANGE, OFFSET_RANGE))
    }

    /** Сдвиг уже в нуле — кнопку «Сбросить» не показываем. */
    fun canReset(offsetSec: Double): Boolean = LyricsClock.offsetToMs(offsetSec) != 0
}

/**
 * Часы текста над [LyricsPlaybackClock]: позиция плеера приходит редко (тик ~0,5 с), между тиками время идёт само.
 * Перемотка назад — часы встают на новую позицию (иначе они «не откатываются»). Зовут с главного потока.
 * [now] — монотонное время в секундах.
 */
class LyricsTimeline(private val now: () -> Double = { System.nanoTime() / NANOS }) {
    private val clock = LyricsPlaybackClock()
    private var playing = false
    private var rate = 1.0
    private var lastSample: Double? = null
    private var seekRevision = 0L

    fun update(snapshot: LyricsPlayerSnapshot) {
        val reset = seekRevision != snapshot.seekRevision
        seekRevision = snapshot.seekRevision
        update(snapshot.positionMs, snapshot.durationMs, snapshot.playing, snapshot.rate, reset)
    }

    /** Новая позиция, длина, состояние или скорость плеера. */
    fun update(positionMs: Long, durationMs: Long, playing: Boolean, rate: Double, reset: Boolean = false) {
        val position = positionMs / MS
        val ts = now()
        clock.duration = if (durationMs > 0) durationMs / MS else Double.POSITIVE_INFINITY
        // Do not mistake the gap between a delayed sample and projected time for a transport seek.
        val movedBack = lastSample?.let { it - position > LyricsPlaybackClock.HARD_SYNC } == true
        lastSample = position
        if (reset || movedBack) clock.seek(position)
        when {
            !playing -> {
                clock.hold(position)
                this.playing = false
            }
            reset || movedBack || !this.playing -> start(position, ts, rate)
            rate != this.rate -> {
                this.rate = rate
                clock.setRate(rate, position, ts)
            }
            else -> clock.sample(position, ts)
        }
    }

    /** Мы сами перемотали (тап по строке) — часы встают на место сразу, не дожидаясь тика плеера. */
    fun seek(positionMs: Long) {
        val position = positionMs / MS
        clock.seek(position)
        if (playing) start(position, now(), rate)
    }

    /** Секунды трека сейчас (без сдвига текста). */
    fun read(): Double = clock.read(now())

    private fun start(position: Double, ts: Double, rate: Double) {
        this.rate = rate
        playing = true
        clock.play(position, ts, rate)
    }

    private companion object {
        const val NANOS = 1_000_000_000.0
        const val MS = 1000.0
    }
}
