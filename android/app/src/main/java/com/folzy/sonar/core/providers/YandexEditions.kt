package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Track
import kotlin.math.abs

internal object YandexEditions {
    private val clean = Regex("""\s*[\[(](?:clean(?: version| edit)?|censored|без мата|цензура)[\])]\s*$""", RegexOption.IGNORE_CASE)
    private val explicit = Regex("""\s*[\[(](?:explicit(?: version)?|uncensored|без цензуры)[\])]\s*$""", RegexOption.IGNORE_CASE)
    private val spaces = Regex("\\s+")

    private fun normalize(text: String) = text.trim().lowercase().replace(spaces, " ")

    fun query(track: Track) = "${track.artist} ${track.title.replace(explicit, "")}"

    fun cleanVersion(track: Track, rows: List<Track>): Track? {
        if (!track.ref.startsWith("ym:") || !track.explicit || track.durationMs <= 0) return null
        val title = normalize(track.title.replace(explicit, ""))
        val artist = normalize(track.artist)
        if (title.isEmpty() || artist.isEmpty()) return null
        return rows.asSequence().filter {
            it.ref.startsWith("ym:") && it.ref != track.ref && it.available && !it.explicit &&
                it.durationMs > 0 && abs(it.durationMs.toLong() - track.durationMs) <= 2000 &&
                normalize(it.artist) == artist && clean.containsMatchIn(it.title) &&
                normalize(it.title.replace(clean, "")) == title
        }.minByOrNull { abs(it.durationMs.toLong() - track.durationMs) }
    }
}
