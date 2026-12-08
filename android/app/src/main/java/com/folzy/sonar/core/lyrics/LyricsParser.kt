package com.folzy.sonar.core.lyrics

import kotlin.math.max
import kotlin.math.min

// Разбор текстов: LRC (lrclib, свой текст Sonar), enhanced-LRC (слова — `<мм:сс.xx>`), обычный текст (plain lrclib,
// Genius). Порт `ios/Sonar/Core/Lyrics/LyricsParser.swift` (на ПК — `parse_lrc` / `plain_lines` в
// `windows/src-tauri/src/lyrics/mod.rs`). **Правила разбора менять во всех местах: ПК, iOS, Android.** Не перенесено: YRC NetEase.

object LyricsParser {
    /** Последняя строка длится до конца трека, но не дольше 10 с. */
    const val LAST_LINE_MAX = 10.0

    private val timeTag = Regex("""\[(\d+):(\d+(?:[.:]\d+)?)\]""")
    private val wordTag = Regex("""<(\d+):(\d+(?:[.:]\d+)?)>""")
    private val offsetTag = Regex("""(?i)^\[offset:\s*([+-]?\d+)\s*\]""")

    private fun seconds(minutes: String, rest: String): Double =
        (minutes.toDoubleOrNull() ?: 0.0) * 60 + (rest.replace(':', '.').toDoubleOrNull() ?: 0.0)

    /** Строка целиком в скобках — бэк-вокал. */
    fun isBackground(text: String): Boolean {
        val t = text.trim()
        return t.length > 2 && t.startsWith("(") && t.endsWith(")")
    }

    /** Черновое слово: конец ещё не известен (`end < 0`) — считается потом. */
    private data class RawWord(val start: Double, val end: Double, val text: String, val spaceAfter: Boolean)

    private class RawLine(val start: Double, val text: String, val words: List<RawWord>)

    /** Слова enhanced-LRC (`<мм:сс.xx>слово`). Нет тегов — пустой список. */
    private fun parseWords(raw: String, shift: Double): Pair<String, List<RawWord>> {
        val tags = wordTag.findAll(raw).toList()
        if (tags.isEmpty()) return raw.trim() to emptyList()
        val words = mutableListOf<RawWord>()
        for ((i, tag) in tags.withIndex()) {
            val chunkStart = tag.range.last + 1
            val chunkEnd = if (i + 1 < tags.size) tags[i + 1].range.first else raw.length
            val chunk = raw.substring(chunkStart, chunkEnd)
            val body = chunk.trim()
            val time = max(0.0, seconds(tag.groupValues[1], tag.groupValues[2]) - shift)
            if (body.isEmpty()) {
                // пустой тег в конце строки — конец последнего слова
                val last = words.lastOrNull()
                if (last != null) words[words.lastIndex] = last.copy(end = max(time, last.start))
                continue
            }
            words += RawWord(time, -1.0, body, chunk.endsWith(" ") || chunk.endsWith("\t"))
        }
        val joined = words.joinToString("") { if (it.spaceAfter) it.text + " " else it.text }.trim()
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
            val (body, words) = parseWords(raw.substring(end), shift)
            for (t in times) {
                val time = max(0.0, t - shift)
                // у повтора строки (несколько таймкодов) слова сдвигаются вместе с ней
                val base = words.firstOrNull()?.start ?: time
                val moved = words.map { word ->
                    word.copy(
                        start = time + max(0.0, word.start - base),
                        end = if (word.end >= 0) time + max(0.0, word.end - base) else word.end,
                    )
                }
                raws += RawLine(time, body, moved)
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
    private fun finish(lines: List<RawLine>, trackLength: Double): List<LyricLine> =
        lines.mapIndexed { i, line ->
            val end = when {
                i + 1 < lines.size -> lines[i + 1].start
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
            LyricLine(i, line.start, lineEnd, line.text, words, isBackground(line.text))
        }

    /** Обычный текст (plain из lrclib, Genius) — строки без таймкодов; подряд пустые — одна. */
    fun plainLines(text: String): List<LyricLine> {
        val out = mutableListOf<LyricLine>()
        for (raw in text.split('\n')) {
            val t = raw.trim()
            if (t.isEmpty() && (out.isEmpty() || out.last().text.isEmpty())) continue
            out += LyricLine(out.size, 0.0, 0.0, t, emptyList(), isBackground(t))
        }
        while (out.lastOrNull()?.text?.isEmpty() == true) out.removeAt(out.lastIndex)
        return out
    }
}
