package com.folzy.sonar.core.share

import java.util.regex.Pattern
import kotlin.math.ceil
import kotlin.math.floor

/** Same format, width, row budget and balanced wrapping as the iPhone/desktop lyric card. */
internal object LyricCardLayout {
    const val maxLines = 4
    const val textWidth = 880f
    enum class Format(val width: Int, val height: Int, val maxSize: Int, val minSize: Int, val maxRows: Int) {
        Feed(1080, 1350, 76, 44, 7), Story(1080, 1920, 88, 48, 10)
    }
    data class Result(val size: Int, val verses: List<List<String>>, val truncated: Boolean)
    // java.util.regex's extended grapheme cluster preserves combining sequences and joined emoji.
    private val grapheme = Pattern.compile("\\X")
    private fun chars(text: String): List<String> = buildList {
        val matcher = grapheme.matcher(text)
        while (matcher.find()) add(matcher.group())
    }

    private fun tokens(text: String, glue: Boolean): List<String> = buildList {
        var held = ""
        for (word in text.split(Regex("\\s+|\\p{Z}+")).filter(String::isNotBlank)) {
            val token = if (held.isEmpty()) word else "$held $word"
            val short = word.codePointCount(0, word.length) in 1..2 && word.codePoints().allMatch(Character::isLetter)
            if (glue && short) held = token else {
                add(token)
                held = ""
            }
        }
        if (held.isNotEmpty()) add(held)
    }

    private fun greedy(words: List<String>, size: Int, width: Float, measure: (String, Int) -> Float): List<String> = buildList {
        fun fits(s: String) = measure(s, size) <= width
        var line = ""
        for (word in words) {
            val next = if (line.isEmpty()) word else "$line $word"
            when {
                fits(next) -> line = next
                fits(word) -> { if (line.isNotEmpty()) add(line); line = word }
                else -> {
                    var current = if (line.isEmpty()) "" else "$line "
                    for (ch in chars(word)) {
                        if (current.isNotBlank() && !fits(current + ch)) {
                            add(current.trimEnd())
                            current = ch
                        } else current += ch
                    }
                    line = current
                }
            }
        }
        if (line.isNotEmpty()) add(line)
    }

    internal fun wrap(text: String, size: Int, width: Float, measure: (String, Int) -> Float): List<String> {
        var words = tokens(text, true)
        if (words.any { measure(it, size) > width }) words = tokens(text, false)
        val rows = greedy(words, size, width, measure)
        if (rows.size < 2) return rows
        var lo = ceil(words.maxOfOrNull { measure(it, size) } ?: 0f).toInt()
        var hi = floor(width).toInt()
        if (lo > hi) return rows
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (greedy(words, size, mid.toFloat(), measure).size <= rows.size) hi = mid else lo = mid + 1
        }
        return greedy(words, size, lo.toFloat(), measure)
    }

    internal fun fit(text: String, size: Int, width: Float, measure: (String, Int) -> Float, force: Boolean = false): String {
        if (!force && measure(text, size) <= width) return text
        val parts = chars(text).toMutableList()
        while (parts.isNotEmpty() && measure(parts.joinToString("").trimEnd() + "…", size) > width) parts.removeAt(parts.lastIndex)
        return parts.joinToString("").trimEnd() + "…"
    }

    fun layout(lines: List<String>, format: Format, measure: (String, Int) -> Float): Result {
        val picked = lines.map(String::trim).filter(String::isNotEmpty)
        val kept = picked.take(maxLines)
        fun at(size: Int) = kept.map { wrap(it, size, textWidth, measure) }
        for (size in format.maxSize downTo format.minSize step 4) {
            val verses = at(size)
            if (verses.sumOf { it.size } <= format.maxRows) return Result(size, verses, picked.size > maxLines)
        }
        var left = format.maxRows
        val verses = buildList {
            for (verse in at(format.minSize)) {
                if (left <= 0) break
                val rows = verse.take(left).toMutableList()
                left -= rows.size
                add(rows)
            }
        }.map { it.toMutableList() }
        // This path always drops at least one row (including when the previous verse fits exactly).
        verses.lastOrNull()?.let { rows ->
            if (rows.isNotEmpty()) rows[rows.lastIndex] = fit(rows.last(), format.minSize, textWidth, measure, force = true)
        }
        return Result(format.minSize, verses, true)
    }
}

/** Selection uses source order, refuses a fifth choice and never takes a blank or out-of-range row. */
internal object LyricCardSelection {
    /** Published playback may lag the immediate account boundary. Both must match to admit new rows. */
    fun currentGeneration(captured: Long, published: Long, immediate: Long): Boolean =
        captured == published && captured == immediate

    /** Check both immediate ownership authorities in addition to the request's track/edition. */
    fun currentOwner(owner: Long, currentOwner: Long, generation: Long, immediateGeneration: Long): Boolean =
        owner == currentOwner && generation == immediateGeneration

    fun toggle(picked: List<Int>, index: Int, lines: List<String>): List<Int> = when {
        index in picked -> picked.filter { it != index }
        index !in lines.indices || lines[index].isBlank() || picked.size >= LyricCardLayout.maxLines -> picked
        else -> (picked + index).sorted()
    }

    fun texts(picked: List<Int>, lines: List<String>): List<String> =
        picked.distinct().sorted().mapNotNull { lines.getOrNull(it)?.takeIf(String::isNotBlank) }.take(LyricCardLayout.maxLines)
}

/** Final effect admission after permission/dispatcher hops; pending rows belong only to this request. */
internal object LyricCardWrite {
    fun checkCurrent(current: () -> Boolean) {
        check(current()) { "Inactive lyric card" }
    }

    fun <T> pending(current: () -> Boolean, create: () -> T, write: (T) -> Unit, publish: (T) -> Unit, discard: (T) -> Unit) {
        checkCurrent(current)
        val item = create()
        try {
            checkCurrent(current)
            write(item)
            checkCurrent(current)
            publish(item)
        } catch (failure: Exception) {
            discard(item)
            throw failure
        }
    }

    fun external(current: () -> Boolean, write: () -> Unit) {
        checkCurrent(current)
        write()
    }
}
