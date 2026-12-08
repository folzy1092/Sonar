package com.folzy.sonar.core.lyrics

import java.util.Locale
import kotlin.math.roundToInt

// `lyricsfile` из lrclib (`hasWordSync`) — YAML с пословным временем → enhanced-LRC для `LyricsParser.parseLRC`.
// Порт `ios/Sonar/Core/Lyrics/Lyricsfile.swift` (на ПК — `windows/src-tauri/src/lyrics/lyricsfile.rs`): разбираем только то,
// что отдаёт lrclib (`lines:` → `- text / start_ms / end_ms / words:` → `  - text / start_ms`); другое — не наш формат,
// `null`. **Правила менять во всех местах: ПК, iOS, Android**, общий пример —
// `windows/src-tauri/src/lyrics/lyricsfile.fixture.json` (его читает `LyricsfileTest`).
object Lyricsfile {
    /** Промежуток между строками длиннее — вставляем пустую строку-паузу (как в обычном LRC lrclib). */
    const val PAUSE_MS = 3000

    /** Время дальше суток — мусор: считаем, что времени нет. */
    const val MAX_MS = 86_400_000

    private const val MS_PER_MINUTE = 60_000
    private const val MS_PER_SECOND = 1000
    private const val UNICODE_ESCAPE_LENGTH = 4

    private class Word(var text: String = "", var start: Int? = null)

    private class Line(var text: String = "", var start: Int? = null, var end: Int? = null, val words: MutableList<Word> = mutableListOf()) {
        val worded: Boolean get() = words.isNotEmpty() && words.all { it.start != null }
    }

    /** Скаляр YAML: `'…'` (`''` — кавычка), `"…"` (простые escape), иначе как есть. `null` — не разобрать. */
    fun scalar(raw: String): String? {
        val v = raw.trim()
        if (v.startsWith("'")) {
            if (v.length < 2 || !v.endsWith("'")) return null
            return v.substring(1, v.length - 1).replace("''", "'")
        }
        if (v.startsWith("\"")) {
            if (v.length < 2 || !v.endsWith("\"")) return null
            return unescape(v.substring(1, v.length - 1))
        }
        return if (v == "~" || v == "null") "" else v
    }

    private fun unescape(body: String): String? {
        val out = StringBuilder()
        var i = 0
        while (i < body.length) {
            val c = body[i++]
            if (c != '\\') {
                out.append(c)
                continue
            }
            if (i >= body.length) return null
            when (val e = body[i++]) {
                'n' -> out.append('\n')
                't' -> out.append('\t')
                'u' -> {
                    val hex = body.substring(i, minOf(body.length, i + UNICODE_ESCAPE_LENGTH))
                    i += hex.length
                    val code = if (hex.all { it.isHexDigit() }) hex.toIntOrNull(16) else null
                    if (code == null || code > Character.MAX_CODE_POINT || code in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code) return null
                    out.appendCodePoint(code)
                }
                else -> out.append(e)
            }
        }
        return out.toString()
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** `ключ: значение` → (ключ, значение). Строка без `:` — не наш формат. */
    private fun keyValue(t: String): Pair<String, String>? {
        if (t.endsWith(":")) return t.dropLast(1) to ""
        val at = t.indexOf(": ")
        if (at < 0) return null
        return t.substring(0, at) to t.substring(at + 2)
    }

    private fun ms(v: String): Int? {
        val x = v.trim().toDoubleOrNull() ?: return null
        return if (x >= 0 && x <= MAX_MS) x.roundToInt() else null
    }

    private fun setLine(line: Line, t: String): Boolean {
        val (key, value) = keyValue(t) ?: return false
        when (key) {
            "text" -> line.text = scalar(value) ?: return false
            "start_ms" -> line.start = ms(value)
            "end_ms" -> line.end = ms(value)
        }
        return true
    }

    private fun setWord(word: Word, t: String): Boolean {
        val (key, value) = keyValue(t) ?: return false
        when (key) {
            "text" -> word.text = scalar(value) ?: return false
            "start_ms" -> word.start = ms(value)
        }
        return true
    }

    private fun parse(src: String): List<Line>? {
        val lines = mutableListOf<Line>()
        var inLines = false
        for (rawLine in src.split('\n')) {
            val raw = rawLine.removeSuffix("\r")
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val t = raw.trimStart(' ')
            val indent = raw.length - t.length
            if (indent == 0) {
                if (inLines && t.startsWith("- ")) {
                    val line = Line()
                    if (!setLine(line, t.substring(2))) return null
                    lines += line
                } else {
                    inLines = t == "lines:"
                }
                continue
            }
            if (!inLines) continue
            val line = lines.lastOrNull() ?: return null
            when (indent) {
                2 -> if (t.startsWith("- ")) {
                    val word = Word()
                    if (!setWord(word, t.substring(2))) return null
                    line.words += word
                } else if (!setLine(line, t)) {
                    return null
                }
                4 -> {
                    val word = line.words.lastOrNull() ?: return null
                    if (!setWord(word, t)) return null
                }
                else -> return null
            }
        }
        return lines
    }

    fun stamp(ms: Int): String =
        String.format(Locale.ROOT, "%02d:%02d.%03d", ms / MS_PER_MINUTE, ms / MS_PER_SECOND % 60, ms % MS_PER_SECOND)

    /**
     * `lyricsfile` → enhanced-LRC (`[мм:сс.ммм]<мм:сс.ммм>слово …<конец>`). Ни одной строки со словами — `null`: тогда
     * берётся обычный `syncedLyrics`.
     */
    fun toLRC(src: String): String? {
        val parsed = parse(src) ?: return null
        val lines = parsed.filter { it.start != null }
        if (lines.none { it.worded }) return null
        val out = mutableListOf<String>()
        for ((i, l) in lines.withIndex()) {
            val start = l.start ?: 0
            // строка начинается с первого слова: parseLRC ставит первое слово на время строки
            val first = if (l.worded) l.words.first().start ?: start else start
            val row = StringBuilder("[${stamp(first)}]")
            if (l.worded) {
                for (w in l.words) row.append("<${stamp(w.start ?: start)}>${w.text}")
                val last = l.words.last().start ?: start
                val end = l.end
                if (end != null && end > last) row.append("<${stamp(end)}>")
            } else {
                row.append(l.text.trim())
            }
            out += row.toString()
            val end = l.end
            val next = lines.getOrNull(i + 1)?.start
            if (end != null && next != null && next >= end + PAUSE_MS) out += "[${stamp(end)}]"
        }
        return out.joinToString("\n")
    }
}
