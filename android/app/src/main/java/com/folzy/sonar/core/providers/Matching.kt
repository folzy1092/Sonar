package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.text.TitleSplit
import com.folzy.sonar.core.text.TrackText
import kotlin.math.abs

// Тот же трек на другом сервисе — порт `ios/Sonar/Core/Providers/Matching.swift` (на ПК — `providers/matching.rs`).
// **Менять во всех местах: iOS, Windows, Android.** Правила строгие — лучше сыграть свой сервис, чем чужую версию:
// длительность ±3 с, исполнитель совпадает, название почти одинаковое (≥ 0.9), а «версии» (remix, live, sped up,
// slowed…) совпадают с обеих сторон. Та же сверка ищет трек в резервном сервисе (`Fallback.kt`).

/** Что искать и с чем сверять: исполнители-кандидаты, названия, длительность и «версии» исходного названия. */
data class TrackMatch(
    /** Исполнители-кандидаты: из «АРТИСТ - ТРЕК», из метаданных, залившего, фиты. */
    val artists: List<String>,
    val titles: List<String>,
    val durationMs: Int,
    /** Слова «версий» исходного названия — у найденного должны быть те же. */
    val versions: Set<String>,
    /** Метаданные сверяем при импорте. Не считаем неразмеченную запись чистой версией. */
    val explicit: Boolean = false,
) {
    /** Запросы к поиску по порядку. */
    val queries: List<String>
        get() {
            val out = mutableListOf<String>()
            val title = titles.firstOrNull() ?: return out
            for (artist in artists.take(QUERY_ARTISTS)) {
                val query = "${TrackText.firstArtist(artist)} $title"
                if (query !in out) out += query
            }
            return out
        }

    /**
     * Лучший кандидат из выдачи или null. `reuploads` — кандидаты с SoundCloud: у них настоящий артист часто в названии
     * «АРТИСТ - ТРЕК». Недоступные (`available == false`) не берём: их и заменяем.
     */
    fun best(candidates: List<Track>, reuploads: Boolean = false): Track? {
        var bestTrack: Track? = null
        var bestScore = 0.0
        for (candidate in candidates) {
            if (!candidate.available) continue
            val score = score(candidate, reuploads) ?: continue
            if (bestTrack == null || score > bestScore) {
                bestTrack = candidate
                bestScore = score
            }
        }
        return bestTrack
    }

    /**
     * Похожесть названия (0.9…1.0), если кандидат — тот же трек; иначе null. Доступность не смотрит — это общая сверка
     * для резерва, импорта по ссылке и дублей.
     */
    fun score(candidate: Track, reuploads: Boolean = false): Double? {
        if (durationMs > 0 && candidate.durationMs > 0 && abs(durationMs - candidate.durationMs) > MAX_DURATION_DIFF_MS) return null
        val names = (candidate.artists.map { TrackText.norm(it.name) } + artistNames(candidate.artist)).toMutableList()
        val foundTitles = mutableListOf(TrackText.norm(recordingTitle(candidate.title)))
        if (reuploads) {
            TitleSplit.reuploadVariants(candidate.artist, candidate.title).firstOrNull()?.let { reupload ->
                names += artistNames(reupload.artist)
                foundTitles += TrackText.norm(recordingTitle(reupload.title))
            }
        }
        val wanted = artists.flatMap(::artistNames).toSet()
        val theirs = names.filter { it.isNotEmpty() }.toSet()
        if (theirs.none { it in wanted } || versionsOf(candidate.title) != versions) return null
        foundTitles.removeAll { it.isEmpty() }
        if (foundTitles.isEmpty()) return null
        // У двух записей может отличаться всего пара букв в имени ремиксера или месте концерта.
        // Если очистка сняла весь блок с пометкой ремикса, одного названия оригинала недостаточно.
        val strict = versions.intersect(namedVersions)
        if (versions.isNotEmpty()) {
            val exact = foundTitles.any { found ->
                strict.all { it in found } && titles.any { TrackText.norm(it) == found }
            }
            return if (exact) 1.0 else null
        }
        val score = titles.maxOfOrNull { title ->
            foundTitles.maxOf { TrackText.similarity(TrackText.norm(title), it) }
        } ?: 0.0
        return if (score >= MIN_TITLE) score else null
    }

    companion object {
        const val MAX_DURATION_DIFF_MS = 3000
        const val MIN_TITLE = 0.9
        private const val QUERY_ARTISTS = 2

        private val namedVersions = setOf("remix", "rmx", "ремикс", "live", "лайв")
        private val versionWords = setOf(
            "remix", "rmx", "live", "acoustic", "sped", "speed", "slowed", "reverb", "nightcore", "instrumental", "karaoke",
            "cover", "edit", "clean", "explicit", "mix", "version", "demo", "remaster", "remastered",
            "ремастер", "концерт", "ремикс", "лайв", "акустика", "акустическая",
        )
        private val word = Regex("""[\p{L}\p{N}]+""")
        private val artistSplit = Regex("""(?iu)\s*,\s*|\s+(?:&|feat\.?|ft\.?|x|\+|×|и|and|with|w/)\s+""")

        /** Слова «версий» в названии. */
        private fun recordingTitle(title: String): String {
            val clean = TrackText.cleanTitle(title)
            return if (clean != title && versionsOf(clean) != versionsOf(title)) title.trim() else clean
        }

        // Общая пометка без года не разделяет дубли. Уточнение версии сохраняем.
        private val bareRemaster = Regex("""[(\[]\s*remaster(?:ed)?\s*[)\]]""")

        fun versionsOf(text: String): Set<String> = buildSet {
            val lower = text.lowercase()
            val title = if ("remaster" in lower) bareRemaster.replace(lower, " ") else lower
            var previous: String? = null
            for (match in word.findAll(title)) {
                val value = match.value
                when {
                    value == "spedup" -> add("sped")
                    value == "speedup" -> add("speed")
                    value == "radioedit" || (value == "edit" && previous == "radio") -> {
                        add("radioedit")
                        add("edit")
                    }
                    value in versionWords -> add(value)
                }
                previous = value
            }
        }

        fun artistNames(text: String): List<String> =
            artistSplit.split(text).map(TrackText::norm).filter { it.isNotEmpty() }

        /** uploader — ник залившего на SoundCloud, metaArtist — `publisher_metadata.artist`. */
        fun soundCloud(uploader: String, metaArtist: String?, title: String, durationMs: Int): TrackMatch {
            val artists = mutableListOf<String>()
            val titles = mutableListOf<String>()
            val named = listOf(metaArtist.orEmpty(), uploader).map { it.trim { c -> c.isWhitespace() } }.filter { it.isNotEmpty() }
            // перезалив «АРТИСТ - ТРЕК»: первый вариант разбора (docs/TITLE_SPLIT.md)
            TitleSplit.reuploadVariants(named.firstOrNull().orEmpty(), title).firstOrNull()?.let { reupload ->
                artists += reupload.artist
                titles += recordingTitle(reupload.title)
            }
            for (artist in named) if (artist !in artists) artists += artist
            val keyword = TrackText.keywordTitle(title)
            val markers = versionsOf(title)
            val forms = listOfNotNull(recordingTitle(title), keyword.core.takeIf { markers.isEmpty() })
            for (candidate in forms) {
                if (candidate.isNotEmpty() && candidate !in titles) titles += candidate
            }
            artists += keyword.feats
            return TrackMatch(artists, titles, durationMs, markers)
        }

        /**
         * Трек Sonar → что искать на другом сервисе: SoundCloud — как `soundCloud(…)` (залил — исполнитель, «АРТИСТ - ТРЕК»
         * в названии), остальные — их артисты и название.
         */
        fun from(track: Track): TrackMatch {
            if (track.service == Service.Soundcloud) {
                return soundCloud(track.artist, null, track.title, track.durationMs).copy(explicit = track.explicit)
            }
            var artists = track.artists.map { it.name }.filter { it.isNotBlank() }
            if (artists.isEmpty()) artists = listOf(track.artist)
            val titles = mutableListOf<String>()
            val keyword = TrackText.keywordTitle(track.title)
            val markers = versionsOf(track.title)
            val forms = listOfNotNull(recordingTitle(track.title), keyword.core.takeIf { markers.isEmpty() })
            for (candidate in forms) {
                if (candidate.isNotEmpty() && candidate !in titles) titles += candidate
            }
            return TrackMatch(artists, titles, track.durationMs, markers, track.explicit)
        }

        /**
         * Один ли это трек (по метаданным, без сети) — в обе стороны: перезалив «АРТИСТ - ТРЕК» с SoundCloud совпадает
         * с треком Яндекса и наоборот. Порт `same_track` из `providers/matching.rs`.
         */
        fun sameTrack(a: Track, b: Track): Boolean =
            a.ref == b.ref ||
                from(a).score(b, reuploads = b.service == Service.Soundcloud) != null ||
                from(b).score(a, reuploads = a.service == Service.Soundcloud) != null
    }
}
