package com.folzy.sonar.core.lyrics

import kotlinx.serialization.Serializable

@Serializable
data class LyricMark(val line: Int, val at: Double)

/** Секунды в записи, не прошедшее время по часам телефона. Исходный кэш остаётся неизменным. */
@Serializable
data class LyricsDrift(val first: LyricMark, val last: LyricMark) {
    fun applyTo(source: Lyrics): Lyrics? {
        if (!source.synced || !first.at.isFinite() || !last.at.isFinite() || first.at < 0) return null
        val a = source.lines.getOrNull(first.line)?.start ?: return null
        val b = source.lines.getOrNull(last.line)?.start ?: return null
        val rate = (last.at - first.at) / (b - a)
        if (b - a < 5 || rate !in 0.8..1.2) return null
        fun time(value: Double) = (first.at + (value - a) * rate).coerceAtLeast(0.0)
        return source.copy(lines = source.lines.map { row ->
            row.copy(start = time(row.start), end = time(row.end), words = row.words.map {
                it.copy(start = time(it.start), end = time(it.end))
            })
        })
    }

    companion object {
        fun key(account: String?, ref: String, original: Lyrics): String {
            val owner = account?.let { "${it.length}:$it" } ?: "-"
            return "lyrics.drift.v1:$owner:${ref.length}:$ref:${original.source}:${original.lines.hashCode()}"
        }
    }
}
