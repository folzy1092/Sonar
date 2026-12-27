package com.folzy.sonar.playback.wave

internal enum class WaveDiscovery(private val tenths: Int) {
    Low(1),
    Medium(4),
    High(7),
    ;

    companion object {
        fun fromSetting(raw: String?): WaveDiscovery = when (raw) {
            "low" -> Low
            "high" -> High
            else -> Medium
        }
    }

    private fun target(count: Int): Int = count / 10 * tenths + ((count % 10) * tenths + 5) / 10

    /** Считаем долю по фактически выбранным записям, в том числе для неполной порции. */
    fun shortage(count: Int, unknown: Int): Boolean = unknown < target(count)

    data class Choice(
        val reference: String,
        val artist: String,
        val seed: String?,
        val known: Boolean,
        val fresh: Boolean,
        val forgotten: Boolean,
        val evidence: Int = 0,
        /** Ключи повторов исполнителей ([WaveRepeats]). */
        val keys: WaveRepeats.Keys = WaveRepeats.Keys.NONE,
    )

    /**
     * Совпадает с windows/src-tauri/src/wave_discovery.rs и WaveDiscovery.swift. Повторы исполнителей ([repeats]) —
     * сразу после стиля: сначала кандидат без повтора, потом с ослабленным интервалом, потом с ослабленным лимитом окна.
     */
    fun order(
        ranked: List<Choice>,
        count: Int,
        served: Map<String, Int>,
        tail: Set<String>,
        artistCap: Int,
        sessionCap: Int,
        seedCap: Int,
        repeats: WaveRepeats.Repeats = WaveRepeats.Repeats(),
    ): List<Int> {
        val size = minOf(count, ranked.size)
        if (size <= 0) return emptyList()
        val out = ArrayList<Int>(size)
        val artists = HashMap<String, Int>()
        val seeds = HashMap<String, Int>()
        val used = HashSet<String>()
        var unknown = 0
        var forgotten = 0
        while (out.size < size) {
            val wantUnknown = target(out.size + 1) > unknown
            val wantForgotten = listOf(2, 5, 8).count { it <= out.size } > forgotten
            val last = out.lastOrNull()?.let { ranked[it].artist }
            val chosen = out.map { ranked[it].keys }
            var best = -1
            var bestScore = Long.MAX_VALUE
            for ((index, track) in ranked.withIndex()) {
                val played = artists[track.artist] ?: 0
                if (track.reference in used || (out.isEmpty() && track.artist in tail) || last == track.artist ||
                    played >= artistCap || played + (served[track.artist] ?: 0) >= sessionCap
                ) continue
                val capped = track.seed?.let { (seeds[it] ?: 0) >= seedCap } ?: false
                val cost = repeats.cost(chosen, track.keys)
                // порядок как кортеж в Rust: стиль, повторы, свежесть, знакомость, лимит сида, «забытые»
                val score = track.evidence * EVIDENCE + cost.level * LEVEL + cost.penalty * 16L +
                    (if (track.fresh) 0 else 8) + (if (track.known == wantUnknown) 4 else 0) +
                    (if (capped) 2 else 0) + (if (track.forgotten == wantForgotten) 0 else 1)
                if (score < bestScore) {
                    best = index
                    bestScore = score
                }
            }
            if (best < 0) break
            val track = ranked[best]
            used += track.reference
            artists[track.artist] = (artists[track.artist] ?: 0) + 1
            track.seed?.let { seeds[it] = (seeds[it] ?: 0) + 1 }
            if (!track.known) unknown++
            if (track.forgotten) forgotten++
            out += best
        }
        return out
    }
}

private const val EVIDENCE = 1_000_000_000L
private const val LEVEL = 100_000_000L
