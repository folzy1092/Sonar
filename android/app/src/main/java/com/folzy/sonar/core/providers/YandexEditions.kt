package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Track
import kotlin.math.abs

internal object YandexEditions {
    /** Scoped bounded metadata only; no stream URL or persisted negatives. */
    class LookupCache {
        sealed interface Admission {
            data class Rows(val rows: List<Track>) : Admission
            data class Probe(val ticket: Any) : Admission
            data object Unavailable : Admission
        }
        private data class Entry(val rows: List<Track>, val at: Long, val ttl: Long)
        private var epoch: Long? = null
        private val entries = HashMap<String, Entry>()
        private var lastProbe: Long? = null
        private var active: Any? = null

        @Synchronized fun clear() { epoch = null; entries.clear(); lastProbe = null; active = null }

        @Synchronized fun begin(query: String, generation: Long, now: Long = System.nanoTime()): Admission {
            if (epoch != generation) { clear(); epoch = generation }
            entries[query]?.let { if (now - it.at < it.ttl) return Admission.Rows(it.rows) }
            lastProbe?.let { if (now - it < 5_000_000_000L) return Admission.Unavailable }
            val ticket = Any()
            active = ticket
            lastProbe = now
            return Admission.Probe(ticket)
        }

        @Synchronized fun finish(query: String, generation: Long, ticket: Any, rows: List<Track>?,
                                 now: Long = System.nanoTime()) {
            if (epoch != generation || active !== ticket) return
            active = null
            if (entries.size >= 128 && query !in entries) entries.clear()
            entries[query] = Entry(rows.orEmpty().take(12), now, if (rows == null) 10_000_000_000L else 300_000_000_000L)
        }
    }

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

    private fun artistIDs(track: Track) = track.artists.map { it.ref }.filter {
        it.startsWith("yma:") && it.length > 4 && it.drop(4).all { digit -> digit in '0'..'9' }
    }.toSet()

    /** Marker-free is unknown; only probe a simple title with strict provider identity. */
    private fun numericTrackRef(ref: String): Boolean = ref.startsWith("ym:") && ref.drop(3).length in 1..20 &&
        ref.drop(3).all { it in '0'..'9' }

    fun needsUnmarkedProbe(track: Track): Boolean = numericTrackRef(track.ref) && !track.explicit && track.durationMs > 0 &&
        normalize(track.title).isNotEmpty() && normalize(track.artist).isNotEmpty() &&
        track.title.none { it in "()[]" } && artistIDs(track).isNotEmpty() && artistIDs(track).size == track.artists.size

    fun needsAlternate(track: Track, censor: Boolean): Boolean {
        if (!track.ref.startsWith("ym:") || track.durationMs <= 0) return false
        return if (censor) track.explicit else !track.explicit && (clean.containsMatchIn(track.title) || needsUnmarkedProbe(track))
    }

    fun preferredVersion(track: Track, rows: List<Track>, censor: Boolean): Track? =
        if (censor) cleanVersion(track, rows) else originalVersion(track, rows)

    private fun sameEditionEvidence(left: Track, right: Track): Boolean =
        left.ref == right.ref && normalize(left.title) == normalize(right.title) && normalize(left.artist) == normalize(right.artist) &&
            left.durationMs == right.durationMs && left.explicit == right.explicit && left.available == right.available &&
            left.artists.size == right.artists.size && left.artists.zip(right.artists).all { (a, b) ->
                a.ref == b.ref && normalize(a.name) == normalize(b.name)
            } && left.album?.ref == right.album?.ref && left.album?.title?.let(::normalize) == right.album?.title?.let(::normalize) &&
            left.releaseYear == right.releaseYear

    fun originalVersion(track: Track, rows: List<Track>): Track? {
        if (!needsAlternate(track, false)) return null
        val title = normalize(track.title.replace(clean, ""))
        val artist = normalize(track.artist)
        if (title.isEmpty() || artist.isEmpty()) return null
        val unmarked = needsUnmarkedProbe(track)
        val matches = rows.filter {
            it.ref.startsWith("ym:") && it.ref != track.ref && it.available && it.explicit &&
                it.durationMs > 0 && abs(it.durationMs.toLong() - track.durationMs) <= (if (unmarked) 250 else 2000) &&
                normalize(it.artist) == artist && artistIDsAgree(track, it) &&
                (!unmarked || (numericTrackRef(it.ref) && artistIDs(track) == artistIDs(it) && artistIDs(it).size == it.artists.size)) &&
                !clean.containsMatchIn(it.title) && normalize(it.title.replace(explicit, "")) == title
        }
        if (unmarked) {
            if (rows.filter { it.ref.startsWith("ym:") }.groupBy { it.ref }.values.any { group -> group.any { !sameEditionEvidence(it, group[0]) } }) return null
            val match = matches.firstOrNull() ?: return null
            if (matches.any { it.ref != match.ref } || rows.any { it.ref == match.ref && !sameEditionEvidence(it, match) }) return null
            return match
        }
        return matches.minByOrNull { abs(it.durationMs.toLong() - track.durationMs) }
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
