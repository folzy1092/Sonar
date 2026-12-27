package com.folzy.sonar.core.lyrics

import kotlin.math.max
import kotlin.math.min

// Разбор текстов: LRC (lrclib, свой текст Sonar), enhanced-LRC (слова — `<мм:сс.xx>` и `[мм:сс.xxx]`), обычный текст (plain lrclib,
// Genius). Порт `ios/Sonar/Core/Lyrics/LyricsParser.swift` (на ПК — `parse_lrc` / `plain_lines` в
// `windows/src-tauri/src/lyrics/mod.rs`). **Правила разбора менять во всех местах: ПК, iOS, Android.** Не перенесено: YRC NetEase.

object LyricsParser {
    /** Последняя строка длится до конца трека, но не дольше 10 с. */
    const val LAST_LINE_MAX = 10.0

    /** Квадратный тег со временем раньше строки больше чем на столько секунд — мусор. */
    private const val GARBAGE_MARGIN = 1.0
    private const val ANGLE_MINUTES = 1
    private const val ANGLE_REST = 2
    private const val SQUARE_MINUTES = 3
    private const val SQUARE_REST = 4

    private val timeTag = Regex("""\[(\d+):(\d+(?:[.:]\d+)?)\]""")
    /** Тег слова внутри строки: `<мм:сс.xx>` (enhanced-LRC) или `[мм:сс.xxx]` (так отдают часть источников). Группы 1–2 — угловой, 3–4 — квадратный. */
    private val wordTag = Regex("""<(\d+):(\d+(?:[.:]\d+)?)>|\[(\d+):(\d+(?:[.:]\d+)?)\]""")
    private val offsetTag = Regex("""(?i)^\[offset:\s*([+-]?\d+)\s*\]""")

    /** Любой остаток таймкода в тексте: `[мм:сс.xxx]` и `<мм:сс.xx>`. */
    private val strayTag = Regex("""\[\d+:\d+(?:[.:]\d+)?\]|<\d+:\d+(?:[.:]\d+)?>""")
    private val spaceRun = Regex("""\s{2,}""")
    private val spaceBeforeComma = Regex("""\s+,""")

    private fun seconds(minutes: String, rest: String): Double =
        (minutes.toDoubleOrNull() ?: 0.0) * 60 + (rest.replace(':', '.').toDoubleOrNull() ?: 0.0)

    /** Строка целиком в скобках — бэк-вокал. */
    fun isBackground(text: String): Boolean {
        val t = text.trim()
        return t.length > 2 && t.startsWith("(") && t.endsWith(")")
    }

    /** Черновое слово: конец ещё не известен (`end < 0`) — считается потом. */
    private data class RawWord(val start: Double, val end: Double, val text: String, val spaceAfter: Boolean)

    private class RawLine(val start: Double, val text: String, val words: List<RawWord>, val voice: String? = null)

    /** Кусок текста строки между тегами; `time` — тег перед ним (`null` — текст до первого тега). */
    private class Segment(val time: Double?, val text: StringBuilder = StringBuilder())

    /** Текст для показа без таймкодов: вырезает `[мм:сс.xxx]` и `<мм:сс.xx>`, схлопывает пробелы, убирает пробел перед запятой. */
    fun stripTimecodes(s: String): String {
        val t = spaceRun.replace(strayTag.replace(s, ""), " ")
        return spaceBeforeComma.replace(t, ",").trim()
    }

    /** Вычистить таймкоды из готового текста (кэш, записанный старым разбором). Слова, ставшие пустыми, выбрасываются. */
    fun sanitize(lyrics: Lyrics): Lyrics = lyrics.copy(
        lines = lyrics.lines.map { line ->
            val words = line.words.mapNotNull { w ->
                if (!strayTag.containsMatchIn(w.text)) return@mapNotNull w
                val t = strayTag.replace(w.text, "").trim()
                if (t.isEmpty()) null else w.copy(text = t)
            }
            line.copy(text = stripTimecodes(line.text), words = words)
        },
    )

    /**
     * Слова внутри строки: теги `<мм:сс.xx>` (enhanced-LRC) и `[мм:сс.xxx]` — тег стоит перед своим словом. [lineStart] —
     * время строки (сырое, без `[offset]`), [shift] — сдвиг. Нет тегов — пустой список.
     *
     * Мусор не показываем никогда: квадратный тег `[00:00.000]` и с временем раньше строки минус 1 с выбрасывается, а
     * текст вокруг него склеивается. Текст до первого тега — слово на времени строки. Время слов не по порядку —
     * пословной синхронизации нет, текст чистый.
     */
    private fun parseWords(raw: String, shift: Double, lineStart: Double): Pair<String, List<RawWord>> {
        val segments = mutableListOf(Segment(null))
        var pos = 0
        for (tag in wordTag.findAll(raw)) {
            segments.last().text.append(raw.substring(pos, tag.range.first))
            pos = tag.range.last + 1
            val square = tag.groups[SQUARE_MINUTES] != null
            val time = if (square) {
                seconds(tag.groupValues[SQUARE_MINUTES], tag.groupValues[SQUARE_REST])
            } else {
                seconds(tag.groupValues[ANGLE_MINUTES], tag.groupValues[ANGLE_REST])
            }
            if (square && (time <= 0.0 || time < lineStart - GARBAGE_MARGIN)) continue
            segments += Segment(time)
        }
        segments.last().text.append(raw.substring(pos))
        if (segments.size == 1) return stripTimecodes(segments[0].text.toString()) to emptyList()
        val tagTimes = segments.mapNotNull { it.time }
        if (tagTimes.zipWithNext().any { (a, b) -> b < a }) {
            return stripTimecodes(segments.joinToString("") { it.text }) to emptyList()
        }
        val firstTime = min(tagTimes.first(), lineStart)
        val words = mutableListOf<RawWord>()
        for (segment in segments) {
            val time = max(0.0, (segment.time ?: firstTime) - shift)
            val chunk = segment.text.toString()
            val body = chunk.trim()
            // пробел в начале куска — пробел после предыдущего слова
            if (chunk.isNotEmpty() && chunk.first().isWhitespace()) {
                words.lastOrNull()?.let { words[words.lastIndex] = it.copy(spaceAfter = true) }
            }
            if (body.isEmpty()) {
                // пустой тег в конце строки — конец последнего слова
                if (segment.time != null) {
                    words.lastOrNull()?.let { words[words.lastIndex] = it.copy(end = max(time, it.start)) }
                }
                continue
            }
            words += RawWord(time, -1.0, body, chunk.last().isWhitespace())
        }
        val joined = stripTimecodes(words.joinToString("") { if (it.spaceAfter) it.text + " " else it.text })
        return joined to words
    }

    /**
     * LRC → строки по времени (LYRICS.md §1): несколько таймкодов на строку, `[offset:±ms]`, пустые строки — паузы,
     * строки в `( )` — бэк-вокал, слова из enhanced-LRC. [trackLength] — длительность трека в секундах (для последней
     * строки), 0 — неизвестна.
     */
    fun parseLRC(source: String, trackLength: Double): List<LyricLine> {
        var shift = 0.0
        val raws = mutableListOf<RawLine>()
        for (rawLine in source.split('\n')) {
            val raw = rawLine.trim('\r')
            val offset = offsetTag.find(raw.trim())
            if (offset != null) {
                // положительный offset в LRC — текст раньше
                shift = (offset.groupValues[1].toDoubleOrNull() ?: 0.0) / 1000
                continue
            }
            // теги должны идти подряд с начала строки
            var end = 0
            val times = mutableListOf<Double>()
            for (tag in timeTag.findAll(raw)) {
                if (raw.substring(end, tag.range.first).isNotBlank()) break
                end = tag.range.last + 1
                times += seconds(tag.groupValues[1], tag.groupValues[2])
            }
            if (times.isEmpty()) continue
            val payload = raw.substring(end).trim()
            val voice = payload.take(2).takeIf { payload.length > 3 && payload[2] == ':' && (it == "v1" || it == "v2" || it == "bg") }
            val value = if (voice == null) payload else payload.drop(3).trimStart()
            val first = times.min()
            val (body, words) = parseWords(value, shift, first)
            // Слово может вступать позже начала строки. Переносим всю фразу от первой
            // метки строки, а не от первого слова (включая повторы и общий offset).
            val base = max(0.0, first - shift)
            for (t in times) {
                val time = max(0.0, t - shift)
                // у повтора строки (несколько таймкодов) слова сдвигаются вместе с ней
                val moved = words.map { word ->
                    word.copy(
                        start = time + max(0.0, word.start - base),
                        end = if (word.end >= 0) time + max(0.0, word.end - base) else word.end,
                    )
                }
                raws += RawLine(time, body, moved, voice)
            }
        }
        // sortedBy устойчивая — как sort_by в Rust
        val sorted = raws.sortedBy { it.start }
        // подряд идущие пустые строки — одна пауза
        val merged = mutableListOf<RawLine>()
        for (line in sorted) {
            if (line.text.isEmpty() && merged.lastOrNull()?.text?.isEmpty() == true) continue
            merged += line
        }
        // пустые строки в начале не нужны: до первой строки и так «•••»
        return finish(merged, trackLength).dropWhile { it.text.isEmpty() }.mapIndexed { index, line -> line.copy(id = index) }
    }

    /** Концы строк и слов: строка — до следующей (последняя — до конца трека, ≤ 10 с), слово без конца — до следующего слова или конца строки. */
    private fun finish(lines: List<RawLine>, trackLength: Double): List<LyricLine> {
        var next = 0
        return lines.mapIndexed { i, line ->
            // У партий с одинаковой меткой общий интервал, порядок строк остаётся исходным.
            while (next < lines.size && lines[next].start == line.start) next++
            val end = when {
                next < lines.size -> lines[next].start
                trackLength > line.start -> min(line.start + LAST_LINE_MAX, trackLength)
                else -> line.start + LAST_LINE_MAX
            }
            val lineEnd = max(end, line.start)
            val words = line.words.mapIndexed { j, w ->
                val wordEnd = when {
                    w.end >= 0 -> w.end
                    j + 1 < line.words.size -> line.words[j + 1].start
                    else -> lineEnd
                }
                LyricWord(
                    start = w.start,
                    end = max(wordEnd, w.start),
                    text = w.text,
                    spaceAfter = j + 1 < line.words.size && w.spaceAfter,
                    isBackground = isBackground(w.text),
                )
            }
            LyricLine(i, line.start, lineEnd, line.text, words, line.voice == "bg" || isBackground(line.text), line.voice?.takeUnless { it == "bg" })
        }
    }

    /** Обычный текст (plain из lrclib, Genius) — строки без таймкодов; подряд пустые — одна. */
    fun plainLines(text: String): List<LyricLine> {
        val out = mutableListOf<LyricLine>()
        for (raw in text.split('\n')) {
            val t = stripTimecodes(raw)
            if (t.isEmpty() && (out.isEmpty() || out.last().text.isEmpty())) continue
            out += LyricLine(out.size, 0.0, 0.0, t, emptyList(), isBackground(t))
        }
        while (out.lastOrNull()?.text?.isEmpty() == true) out.removeAt(out.lastIndex)
        return out
    }
}
