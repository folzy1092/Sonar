package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.text.splitWhitespace
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Чистые функции синхронизации текста (docs/LYRICS.md §3–5): порт `ios/Sonar/Core/Lyrics/LyricsClock.swift` (на ПК —
// `find.ts`, `progress.ts`, `offset.ts`, `clock.ts`, паузы из `LyricsView.svelte`). **Правила менять во всех местах: ПК,
// iOS, Android.** Время `time` — секунды трека УЖЕ со сдвигом (`position + offset`).
// Отличия: `formatOffset` отдаёт только число («+0.250») — единицу «с» подписывает экран через `t(...)`;
// `synthWords` (слова по длине для строк без пословного времени) из `LyricsMotion.swift` лежит здесь, остальной
// `LyricsMotion` (анимации) к ядру не относится.
object LyricsClock {
    /** Нулевая длительность считается как 50 мс — иначе деление на ноль. */
    const val MIN_DURATION = 0.05

    /** Слово длиннее — лёгкая пульсация (`pulse`). */
    const val LONG_WORD = 1.2

    /** Вступление длиннее — сверху «• • •» до первой строки. */
    const val INTRO_GAP = 2.0

    /** Сдвиг текста на трек — не больше ±15 с. */
    const val OFFSET_MAX = 15.0

    /** Дальше стольких строк от прошлой текущей — уже не «следующая строка», а переход. */
    const val SMOOTH_LINES = 3

    private const val PREVIOUS_RADIUS = 2
    private const val MS = 1000.0
    private const val SYNTH_MIN_SPAN = 0.4
    private const val SYNTH_MAX_SPAN = 8.0
    private const val SYNTH_FALLBACK_MIN = 2.5
    private const val SYNTH_FALLBACK_PER_CHAR = 0.08

    // region текущая строка (find.ts)

    /**
     * Индекс текущей строки: последняя с `start <= time`. До первой строки — `null`. [previous] — прошлый индекс: на каждом
     * кадре сначала смотрим рядом с ним (±2), иначе бинарный поиск.
     */
    fun activeLine(lines: List<LyricLine>, time: Double, previous: Int? = null): Int? {
        if (lines.isEmpty()) return null
        val prev = previous ?: -1
        if (hits(lines, prev, time)) return prev.takeIf { it != -1 }
        for (d in 1..PREVIOUS_RADIUS) {
            if (hits(lines, prev + d, time)) return (prev + d).takeIf { it != -1 }
            if (hits(lines, prev - d, time)) return (prev - d).takeIf { it != -1 }
        }
        return binary(lines, time).takeIf { it != -1 }
    }

    private fun hits(lines: List<LyricLine>, i: Int, t: Double): Boolean = i >= -1 && i < lines.size && isActive(lines, i, t)

    private fun binary(lines: List<LyricLine>, t: Double): Int {
        var lo = 0
        var hi = lines.size - 1
        var answer = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].start <= t) {
                answer = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return answer
    }

    private fun isActive(lines: List<LyricLine>, i: Int, t: Double): Boolean {
        if (i == -1) return t < lines[0].start
        return lines[i].start <= t && (i + 1 >= lines.size || lines[i + 1].start > t)
    }

    /**
     * Строка для подписи под названием в плеере: звучащая; в проигрыше (пауза) и до первой строки — ближайшая следующая;
     * после конца последней — `null` (сама [activeLine] держит последнюю строку бесконечно).
     */
    fun peekLine(lines: List<LyricLine>, time: Double): String? {
        val i = activeLine(lines, time)
        if (i != null && !lines[i].isPause && time < lines[i].end) return lines[i].text
        return lines.firstOrNull { it.start > time && !it.isPause }?.text
    }

    // endregion

    // region прокрутка к строке (follow.ts)

    /**
     * Ехать ли к новой текущей строке плавно. Строка за строкой — плавно, а открыли плеер на середине трека, пришёл текст
     * позже, перемотали далеко — сразу на место. `null` — до первой строки.
     */
    fun scrollsSmoothly(from: Int?, to: Int): Boolean = abs(to - (from ?: -1)) <= SMOOTH_LINES

    // endregion

    // region паузы «• • •»

    /** Есть ли «• • •» вступления над первой строкой (первая строка позже 2 с). */
    fun hasIntro(lines: List<LyricLine>): Boolean = (lines.firstOrNull()?.start ?: 0.0) > INTRO_GAP

    /** Сейчас пауза: вступление (до первой строки, если оно длиннее 2 с) или строка-проигрыш (пустая строка LRC). */
    fun isGap(lines: List<LyricLine>, time: Double): Boolean {
        if (lines.isEmpty()) return false
        val i = activeLine(lines, time) ?: return hasIntro(lines)
        return lines[i].isPause
    }

    /** 0…1 для трёх точек паузы: вступление — от 0 до первой строки, проигрыш — по его строке. Не пауза — 0. */
    fun gapProgress(lines: List<LyricLine>, time: Double): Double {
        if (lines.isEmpty()) return 0.0
        val i = activeLine(lines, time) ?: return if (hasIntro(lines)) progress(0.0, lines[0].start, time) else 0.0
        val line = lines[i]
        return if (line.isPause) progress(line.start, line.duration, time) else 0.0
    }

    // endregion

    // region прогресс (progress.ts)

    /** Прогресс отрезка 0…1 (LYRICS.md §4): до начала 0, после конца 1. */
    fun progress(start: Double, duration: Double, time: Double): Double {
        val d = max(duration, MIN_DURATION)
        if (time >= start + d) return 1.0
        if (time < start) return 0.0
        return min(1.0, max(0.0, (time - start) / d))
    }

    /** Прогресс строки целиком (режим «По строкам», строки без слов). */
    fun lineProgress(line: LyricLine, time: Double): Double = progress(line.start, line.duration, time)

    /** 0…1 на каждое слово строки. Нет пословного тайминга — слова строятся по длине; пустая строка — пусто. */
    fun wordProgress(line: LyricLine, time: Double): List<Double> =
        wordsOf(line).map { progress(it.start, it.duration, time) }

    /** Слова строки для караоке: настоящие, а где их нет — по длине слов. */
    fun wordsOf(line: LyricLine): List<LyricWord> = line.words.ifEmpty { synthWords(line) }

    /** Строка без пословного тайминга → слова, время делится по длине (как `LyricsMotion.synthWords`). */
    fun synthWords(line: LyricLine): List<LyricWord> {
        val parts = line.text.splitWhitespace()
        if (parts.isEmpty()) return emptyList()
        val fallback = max(SYNTH_FALLBACK_MIN, SYNTH_FALLBACK_PER_CHAR * line.text.length)
        val span = max(SYNTH_MIN_SPAN, min(if (line.duration > 0) line.duration else fallback, SYNTH_MAX_SPAN))
        val weights = parts.map { (it.length + 1).toDouble() }
        val total = weights.sum()
        var t = line.start
        return parts.mapIndexed { i, text ->
            val duration = span * weights[i] / total
            val word = LyricWord(t, t + duration, text, spaceAfter = i < parts.size - 1)
            t += duration
            word
        }
    }

    /** Пульсация длинного слова: k = sin(π·p)², масштаб 1 + 0.04k. */
    fun pulse(p: Double): Double {
        val s = sin(PI * p)
        return s * s
    }

    // endregion

    // region сдвиг (offset.ts)

    /** Секунды −15…+15, три знака. */
    fun clampOffset(seconds: Double): Double {
        if (!seconds.isFinite()) return 0.0
        val v = min(OFFSET_MAX, max(-OFFSET_MAX, seconds))
        val rounded = roundAway(v * MS) / MS
        return if (rounded == 0.0) 0.0 else rounded
    }

    fun offsetToMs(seconds: Double): Int = roundAway(clampOffset(seconds) * MS).toInt()

    fun offsetFromMs(ms: Int?): Double = clampOffset((ms ?: 0) / MS)

    /** «+0.250», «−1.000», «0.000»; единицу («с») добавляет экран. */
    fun formatOffset(seconds: Double): String {
        val v = clampOffset(seconds)
        val sign = if (v > 0) "+" else if (v < 0) "−" else ""
        return sign + String.format(Locale.ROOT, "%.3f", abs(v))
    }

    /** Как `rounded()` в Swift: половина — от нуля. */
    private fun roundAway(x: Double): Double = if (x < 0) -floor(-x + 0.5) else floor(x + 0.5)

    // endregion
}

/**
 * Часы текста (LYRICS.md §2, порт `clock.ts`): не дёргаются от редких обновлений позиции, идут плавно между ними, не
 * откатываются назад между кадрами (кроме явной перемотки). `ts` — монотонное время кадра в секундах (например,
 * `System.nanoTime() / 1e9` или время кадра Choreographer). Состояние изменяемое, зовут с одного потока (главного).
 */
class LyricsPlaybackClock(var duration: Double = Double.POSITIVE_INFINITY) {
    enum class Mode { RUNNING, RAW }

    private var anchorTime = 0.0
    private var anchorTs = 0.0
    private var rate = 1.0
    private var last = 0.0
    private var mode = Mode.RAW

    /** Позиция плеера на последнем событии — им живёт режим [Mode.RAW]. */
    private var raw = 0.0

    val currentMode: Mode get() = mode

    /** Секунды трека на момент [ts], без монотонности. */
    fun now(ts: Double): Double = if (mode == Mode.RAW) raw else anchorTime + (ts - anchorTs) * rate

    private fun anchor(time: Double, ts: Double) {
        anchorTime = time
        anchorTs = ts
    }

    /** На каждом обновлении позиции плеера. */
    fun sample(playerTime: Double, ts: Double) {
        raw = playerTime
        if (mode != Mode.RUNNING) return
        val diff = playerTime - now(ts)
        if (abs(diff) > HARD_SYNC) anchor(playerTime, ts) else anchor(now(ts) + diff * SOFT, ts)
    }

    /** Играет: новый якорь, часы идут. */
    fun play(playerTime: Double, ts: Double, rate: Double? = null) {
        raw = playerTime
        if (rate != null) this.rate = rate
        anchor(playerTime, ts)
        mode = Mode.RUNNING
    }

    /** Пауза, буферизация: стоим на позиции плеера. */
    fun hold(playerTime: Double) {
        raw = playerTime
        mode = Mode.RAW
    }

    /** Перемотка: стоим и разрешаем откат назад. */
    fun seek(playerTime: Double) {
        hold(playerTime)
        last = 0.0
    }

    /** Новая скорость: новый якорь. */
    fun setRate(rate: Double, playerTime: Double, ts: Double) {
        this.rate = rate
        raw = playerTime
        if (mode == Mode.RUNNING) anchor(playerTime, ts)
    }

    /** Время для кадра: монотонно и в пределах трека. */
    fun read(ts: Double): Double {
        val t = min(max(max(now(ts), last), 0.0), duration)
        last = t
        return t
    }

    companion object {
        /** Расхождение больше — жёсткий перенос якоря, меньше — мягкая подстройка. */
        const val HARD_SYNC = 0.35
        const val SOFT = 0.25
    }
}
