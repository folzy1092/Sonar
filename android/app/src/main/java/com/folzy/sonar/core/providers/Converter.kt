package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.coroutines.cancellation.CancellationException

// «Конвертировать на другой сервис» — порт `ios/Sonar/Core/Providers/Converter.swift`: для каждого трека — тот же на
// SoundCloud, Яндексе или YouTube Music по строгим правилам `TrackMatch` (`Matching.kt`: исполнитель, название ≥ 0.9,
// длительность ±3 с, одинаковые «версии»). Куда сохранить найденное — решает экран (`ConvertSheet`). Трек уже на нужном
// сервисе — сразу в found. **Менять в обоих местах: iOS `Converter.swift`, Android.**

/** Поиск по сервису: запрос, сервис, сколько результатов (в приложении — `MusicCore.search`). */
typealias TrackSearch = suspend (query: String, service: Service, limit: Int) -> List<Track>

/** found — пары в порядке исходного списка, missing — что не нашлось. */
data class ConvertResult(val found: List<Track>, val missing: List<Track>, val failed: List<Track> = emptyList())

private sealed interface MatchOutcome {
    data class Found(val track: Track) : MatchOutcome
    data object Missing : MatchOutcome
    data object Failed : MatchOutcome
}

object Converter {
    /** Сколько треков искать одновременно — не долбить сервис. */
    const val PARALLEL = 4

    private const val SEARCH_LIMIT = 10

    suspend fun convert(tracks: List<Track>, to: Service, core: MusicCore): ConvertResult =
        convert(tracks, to) { query, service, limit -> core.search(query, service, limit) }

    suspend fun convert(tracks: List<Track>, to: Service, search: TrackSearch): ConvertResult {
        val matches = mutableListOf<MatchOutcome>()
        for (chunk in tracks.chunked(PARALLEL)) {
            // Сбой запроса не доказывает, что трека нет на сервисе; отмена идёт наружу.
            matches += coroutineScope {
                chunk.map { track ->
                    async {
                        try {
                            counterpart(track, to, search)?.let { MatchOutcome.Found(it) } ?: MatchOutcome.Missing
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            MatchOutcome.Failed
                        }
                    }
                }.awaitAll()
            }
        }
        val found = mutableListOf<Track>()
        val missing = mutableListOf<Track>()
        val failed = mutableListOf<Track>()
        for ((track, match) in tracks.zip(matches)) {
            when (match) {
                is MatchOutcome.Found -> found += match.track
                MatchOutcome.Missing -> missing += track
                MatchOutcome.Failed -> failed += track
            }
        }
        return ConvertResult(found, missing, failed)
    }

    /** Тот же трек на [service] или null. */
    suspend fun counterpart(track: Track, service: Service, search: TrackSearch): Track? {
        if (track.service == service) return track
        val wanted = TrackMatch.from(track)
        for (query in wanted.queries) {
            val found = search(query, service, SEARCH_LIMIT)
            wanted.best(found, reuploads = service == Service.Soundcloud)?.let { return it }
        }
        return null
    }
}
