package com.folzy.sonar.features.player

import com.folzy.sonar.core.lyrics.Lyrics
import com.folzy.sonar.playback.LyricsLoop
import com.folzy.sonar.playback.LyricsTarget
import kotlin.math.roundToLong

internal data class LyricsSelection(val first: Int, val last: Int? = null) {
    val range: IntRange get() = (last ?: first).let { minOf(first, it)..maxOf(first, it) }

    fun extend(line: Int) = if (last == null) copy(last = line) else LyricsSelection(line)

    fun loop(lyrics: Lyrics, target: LyricsTarget?, offset: Double): LyricsLoop? {
        if (target == null || !lyrics.synced || !offset.isFinite()) return null
        val start = lyrics.lines.getOrNull(range.first)?.start ?: return null
        val endLine = lyrics.lines.getOrNull(range.last) ?: return null
        if (!start.isFinite() || !endLine.start.isFinite() || start > endLine.start) return null
        // Одновременные голоса имеют одну границу. В конце берём конец последней строки или трека.
        val stop = lyrics.lines.asSequence().drop(range.last + 1)
            .firstOrNull { it.start > endLine.start }?.start
            ?: endLine.end.takeIf { it > endLine.start }
        if (stop != null && !stop.isFinite()) return null
        fun at(seconds: Double) = ((seconds - offset) * 1000).roundToLong()
        return LyricsLoop(target, at(start).coerceAtLeast(0), minOf(stop?.let(::at) ?: target.durationMs, target.durationMs))
            .takeIf { it.validFor(target) }
    }
}

internal data class LyricsReading(
    val manual: Boolean = false, val query: String? = null, val hit: Int = 0,
    val selecting: Boolean = false, val selection: LyricsSelection? = null,
) {
    val following: Boolean get() = !manual && query == null && !selecting

    fun matches(lyrics: Lyrics): List<Int> {
        val term = query?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return lyrics.lines.filter { it.text.contains(term, ignoreCase = true) }.map { it.id }
    }

    fun move(delta: Int, count: Int) = if (count > 0) copy(hit = (hit + delta).mod(count)) else this
    fun choose(id: Int) = copy(selection = selection?.extend(id) ?: LyricsSelection(id))
}
