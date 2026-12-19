package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Конвертация на другой сервис — те же случаи, что у `Converter.swift` на iPhone; поиск — фейк, сеть не нужна. */
class ConverterTest {
    private fun source(n: Int, artist: String = "Артист$n") = Track(
        ref = "sc:$n",
        title = "Песня$n",
        artist = artist,
        durationMs = 200_000,
    )

    /** Тот же трек у Яндекса: исполнитель и название совпадают, длительность в пределах ±3 с. */
    private fun twin(n: Int, artist: String = "Артист$n", available: Boolean = true) = Track(
        ref = "ym:$n",
        title = "Песня$n",
        artist = artist,
        artists = listOf(ArtistRef("yma:$n", artist)),
        durationMs = 201_000,
        available = available,
    )

    /** Поиск по словарю «запрос → выдача»; всё остальное — пусто. */
    private fun search(vararg answers: Pair<String, List<Track>>): TrackSearch {
        val map = answers.toMap()
        return { query, _, _ -> map[query].orEmpty() }
    }

    @Test
    fun foundPairsKeepSourceOrderAndMissingAreListed() = runTest {
        val tracks = listOf(source(1), source(2), source(3))
        val result = Converter.convert(tracks, Service.Yandex, search("Артист1 Песня1" to listOf(twin(1)), "Артист3 Песня3" to listOf(twin(3))))
        assertEquals(listOf("ym:1", "ym:3"), result.found.map { it.ref })
        assertEquals(listOf("sc:2"), result.missing.map { it.ref })
    }

    @Test
    fun trackAlreadyOnTargetServiceIsFoundWithoutSearch() = runTest {
        var searches = 0
        val own = twin(1)
        val result = Converter.convert(listOf(own), Service.Yandex) { _, _, _ ->
            searches++
            emptyList()
        }
        assertEquals(listOf(own), result.found)
        assertEquals(0, searches)
    }

    @Test
    fun failedSearchIsDistinctFromMissingAndKeepsOtherMatches() = runTest {
        val tracks = listOf(source(1), source(2), source(3))
        val result = Converter.convert(tracks, Service.Yandex) { query, _, _ ->
            when {
                query.contains("Песня1") -> throw IOException("нет сети")
                query.contains("Песня2") -> listOf(twin(2))
                else -> emptyList()
            }
        }
        assertEquals(listOf("ym:2"), result.found.map { it.ref })
        assertEquals(listOf("sc:3"), result.missing.map { it.ref })
        assertEquals(listOf("sc:1"), result.failed.map { it.ref })
    }

    @Test
    fun secondQueryIsTriedWhenFirstFindsNothing() = runTest {
        // трек не с SoundCloud: его запросы строятся по списку исполнителей — по одному на артиста
        val track = Track(
            ref = "yt:1",
            title = "Песня1",
            artist = "Первый",
            artists = listOf(ArtistRef("yta:1", "Первый"), ArtistRef("yta:2", "Артист1")),
            durationMs = 200_000,
        )
        val seen = mutableListOf<String>()
        val result = Converter.convert(listOf(track), Service.Yandex) { query, _, _ ->
            seen += query
            if (query == "Артист1 Песня1") listOf(twin(1)) else emptyList()
        }
        assertEquals(listOf("ym:1"), result.found.map { it.ref })
        assertEquals(2, seen.size)
    }

    @Test
    fun unavailableCandidateAndWrongDurationAreNotAPair() = runTest {
        val tracks = listOf(source(1), source(2))
        val result = Converter.convert(
            tracks,
            Service.Yandex,
            search(
                "Артист1 Песня1" to listOf(twin(1, available = false)),
                "Артист2 Песня2" to listOf(twin(2).copy(durationMs = 230_000)),
            ),
        )
        assertEquals(emptyList(), result.found)
        assertEquals(2, result.missing.size)
    }

    @Test
    fun searchesAtMostFourTracksAtOnce() = runTest {
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val tracks = (1..10).map(::source)
        val result = Converter.convert(tracks, Service.Yandex) { _, _, _ ->
            peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            delay(100)
            running.decrementAndGet()
            emptyList()
        }
        assertEquals(10, result.missing.size)
        assertEquals(Converter.PARALLEL, peak.get())
    }

    @Test
    fun cancellationIsNotSwallowedAsMissing() = runTest {
        assertFailsWith<CancellationException> {
            Converter.convert(listOf(source(1)), Service.Yandex) { _, _, _ -> throw CancellationException("стоп") }
        }
    }

    @Test
    fun emptyListGivesEmptyResult() = runTest {
        val result = Converter.convert(emptyList(), Service.Youtube, search())
        assertEquals(emptyList(), result.found)
        assertEquals(emptyList(), result.missing)
        assertNull(Converter.counterpart(source(1), Service.Youtube, search()))
    }
}
