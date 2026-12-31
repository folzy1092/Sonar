package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Track
import kotlin.math.abs

internal object YandexEditions {
    private val clean = Regex("""\s*(?:\((?:clean(?: version| edit)?|censored|без мата|цензура)\)|\[(?:clean(?: version| edit)?|censored|без мата|цензура)\])\s*$""", RegexOption.IGNORE_CASE)
    private val explicit = Regex("""\s*(?:\((?:explicit(?: version)?|uncensored|без цензуры)\)|\[(?:explicit(?: version)?|uncensored|без цензуры)\])\s*$""", RegexOption.IGNORE_CASE)
    private val spaces = Regex("\\s+")

    private fun normalize(text: String) = text.trim().lowercase().replace(spaces, " ")

    fun query(track: Track) = "${track.artist} ${track.title.replace(explicit, "").replace(clean, "")}"

    private fun artistIDsAgree(left: Track, right: Track): Boolean {
        fun ids(track: Track) = track.artists.map { it.ref }.filter { it.startsWith("yma:") && it.length > 4 }.toSet()
        val a = ids(left)
        val b = ids(right)
        return a.isEmpty() || b.isEmpty() || a == b
    }

    fun needsAlternate(track: Track, censor: Boolean): Boolean {
        if (!track.ref.startsWith("ym:") || track.durationMs <= 0) return false
        return if (censor) track.explicit else !track.explicit && clean.containsMatchIn(track.title)
    }

    fun preferredVersion(track: Track, rows: List<Track>, censor: Boolean): Track? =
        if (censor) cleanVersion(track, rows) else originalVersion(track, rows)

    fun originalVersion(track: Track, rows: List<Track>): Track? {
        if (!needsAlternate(track, false)) return null
        val title = normalize(track.title.replace(clean, ""))
        val artist = normalize(track.artist)
        if (title.isEmpty() || artist.isEmpty()) return null
        return rows.asSequence().filter {
            it.ref.startsWith("ym:") && it.ref != track.ref && it.available && it.explicit &&
                it.durationMs > 0 && abs(it.durationMs.toLong() - track.durationMs) <= 2000 &&
                normalize(it.artist) == artist && artistIDsAgree(track, it) && !clean.containsMatchIn(it.title) &&
                normalize(it.title.replace(explicit, "")) == title
        }.minByOrNull { abs(it.durationMs.toLong() - track.durationMs) }
    }

    fun cleanVersion(track: Track, rows: List<Track>): Track? {
        if (!track.ref.startsWith("ym:") || !track.explicit || track.durationMs <= 0) return null
        val title = normalize(track.title.replace(explicit, ""))
        val artist = normalize(track.artist)
        if (title.isEmpty() || artist.isEmpty()) return null
        return rows.asSequence().filter {
            it.ref.startsWith("ym:") && it.ref != track.ref && it.available && !it.explicit &&
                it.durationMs > 0 && abs(it.durationMs.toLong() - track.durationMs) <= 2000 &&
                normalize(it.artist) == artist && artistIDsAgree(track, it) && clean.containsMatchIn(it.title) &&
                normalize(it.title.replace(clean, "")) == title
        }.minByOrNull { abs(it.durationMs.toLong() - track.durationMs) }
    }
}
