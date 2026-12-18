package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** Starter preferences do not mutate history/taste. Source lists are fetched independently and consumed round-robin. */
object StarterWavePool {
    fun slots(playedCount: Int): Int = (4 * (20 - playedCount.coerceIn(0, 20)) + 19) / 20

    suspend fun fromArtist(artist: String, liked: List<Track>, excluded: Set<String>, neverArtists: Set<String>,
                           top: suspend (String, Int) -> List<Track>, similar: suspend (String, Int) -> List<Track>): List<Track> {
        fun allowed(t: Track) = t.available && t.ref !in excluded && t.artistKeys.none { it in neverArtists }
        return try {
            withTimeoutOrNull(6_000) {
                val seed = liked.firstOrNull { t -> allowed(t) && t.artists.any { it.ref == artist } }
                    ?: top(artist, 5).firstOrNull { allowed(it) && it.artists.any { credit -> credit.ref == artist } } ?: return@withTimeoutOrNull emptyList()
                val around = try { similar(seed.ref, 9) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                (listOf(seed) + around.filter(::allowed)).distinctBy { it.ref }
            }.orEmpty()
        } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
    }

    suspend fun candidates(source: WaveSource, artists: List<String>, liked: List<Track>, playedCount: Int,
                           excluded: Set<String>, neverArtists: Set<String>, served: Set<String> = emptySet()): List<Track> = coroutineScope {
        val limit = slots(playedCount)
        if (limit == 0) return@coroutineScope emptyList()
        val rows = artists.distinct().take(2).map { ref ->
            async { fromArtist(ref, liked, excluded, neverArtists, source::artistTop, source::similar) }
        }.awaitAll()
        val out = LinkedHashMap<String, Track>()
        for (i in 0 until (rows.maxOfOrNull { it.size } ?: 0)) for (row in rows) {
            row.getOrNull(i)?.takeUnless { it.ref in served }?.let { out.putIfAbsent(it.ref, it) }
            if (out.size == limit) return@coroutineScope out.values.toList()
        }
        out.values.toList()
    }
}
