package com.folzy.sonar.core.search

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineSearch
import com.folzy.sonar.features.library.SourceFilter
import com.folzy.sonar.features.library.TrackListLogic
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.CancellationException
import kotlin.test.assertTrue
import org.junit.Test

class SearchMatchTest {
    private fun track(ref: String, title: String, artist: String = "Синтетика", album: String = "") =
        Track(ref = ref, title = title, artist = artist, album = album.takeIf { it.isNotEmpty() }?.let { AlbumRef("album", it) })

    private val pool = listOf(
        track("live", "Аврора (Live)"), track("alt", "Avrora"), track("title", "Аврора"),
        track("uk", "Привіт"), track("en", "Hello"), track("artist", "Фонарь", "Аврора"),
        track("album", "Апрель", "Север", "Дорога в ночь"),
    )

    @Test fun exactTitleBeatsLiveAndArtistBeforeDeduplicationAndLimit() {
        assertEquals("title", OfflineSearch.match(pool, "аврора", 1).single().ref)
        assertEquals("alt", OfflineSearch.match(pool, "avrora", 1).single().ref)
        val same = listOf(track("sc:1", "Aurora feat. Sky"), track("sc:1", "Aurora"))
        assertEquals("Aurora", OfflineSearch.match(same, "aurora").single().title)
        assertEquals(emptyList(), OfflineSearch.match(pool, "Аврора", 0))
    }

    @Test fun typingErrorsLayoutsAndTransliteration() {
        for (query in listOf("авроар", "авроа", "авррора", "аврораа", "аврона", "fdhjhf")) {
            assertTrue(OfflineSearch.match(pool, query).any { it.ref == "title" }, query)
        }
        for ((q, ref) in listOf(
            "руддщ" to "en", "ghbdsn" to "uk", "privit" to "uk", "pryvit" to "uk", "sever doroga" to "album",
        )) assertTrue(OfflineSearch.match(pool, q).any { it.ref == ref }, q)
        assertEquals(1, OfflineSearch.match(listOf(track("1", "Schastye")), "Счастье").size)
        assertEquals(1, OfflineSearch.match(listOf(track("1", "Жёлтый дождь")), "zheltyy dozhd").size)
    }

    @Test fun leavesShortWordsNumbersAndMultipleErrorsAlone() {
        for ((title, query) in listOf(
            "Дом" to "дым", "Аврора 2023" to "Аврора 2024", "Северный берег" to "Севреный брег",
            "Вечер" to "!!!",
        )) assertTrue(OfflineSearch.match(listOf(track("1", title)), query).isEmpty(), query)
    }

    @Test fun exactNameAtTheEndOfTenThousandRowsStillComesFirst() {
        val list = List(9999) { track("sc:$it", "Северный берег $it") } + track("sc:exact", "Северный берег")
        val result = OfflineSearch.match(list, "Северный берег", 20)
        assertEquals(20, result.size)
        assertEquals("sc:exact", result.first().ref)
        assertEquals(list.take(19), result.drop(1))
    }

    @Test fun playlistSearchReturnsOriginalPositionsIncludingRepeatedRefs() {
        val list = pool + pool[2]
        assertEquals(listOf(2, 7, 5), TrackListLogic.view(list, "аврора", SourceFilter.All).take(3))
        assertEquals(listOf(2, 5, 7), TrackListLogic.view(list, "fdhjhf", SourceFilter.All).take(3))
        assertEquals(list.indices.toList(), TrackListLogic.view(list, "", SourceFilter.All))
    }

    @Test fun correctionRequiresExplicitAcceptanceAndNeverReplacesAnExactCandidate() {
        assertEquals(Autocomplete.Suggestion("Аврора", "", true), Autocomplete.suggest(listOf("Аврора"), "авроар"))
        assertEquals("Аврора", Autocomplete.suggest(listOf("Аврора"), "avrora")?.full)
        assertNull(Autocomplete.suggest(listOf("Аврора живьём", "Аврора"), "аврора"))
        assertEquals("Аврора", Autocomplete.suggest(listOf("Аврора feat. Север", "Аврора"), "fdhjhf")?.full)
        assertEquals("Привіт", Autocomplete.suggest(listOf("Привыт live", "Привіт"), "ghbdsn")?.full)
    }

    @Test fun stopsBeforeScanningAllTenThousandTracksWhenTheQueryChanges() {
        val list = List(10_000) { track("sc:$it", "Берег $it") }
        var checks = 0
        assertFailsWith<CancellationException> {
            OfflineSearch.match(list, "бере", 20) { if (++checks == 2) throw CancellationException() }
        }
        assertEquals(2, checks)
    }

    @Test fun stableLimitedGroupsMatchFullSortOfMixedAndRepeatedRows() {
        val names = listOf("Аврора", "Аврора!", "Авроар", "А", "…а…", "A", "!Ё", "ё", "Ёж",
            "12", "Avrora", "Север", "Ветер", "Море", "")
        val data = List(11_071) { i -> track("sc:${i % 39}", names[i % names.size], names[i % 7], names[i % 11]) } +
            track("sc:11111", "Северный ветер")
        for (q in listOf("Северный ветер", "авроар", "!", "а", "ё", "е", "A", "12", "Avrora", "fdhjhf", "ветер", "се", "море")) {
            val match = SearchMatch(q)
            val expected = data.map { it to match.rank(it) }.filter { it.second != SearchMatch.NO_MATCH }
                .sortedBy { it.second }.map { it.first }.distinctBy { it.ref }.take(17)
            assertEquals(expected, OfflineSearch.match(data, q, 17), q)
        }
    }

    @Test fun oneLetterOrdersPunctuationAndYoCorrectly() {
        val data = listOf(track("1", "Ёж"), track("2", "Фонарь", "ё"), track("3", "…Е!"), track("4", "🕯е"),
            track("5", "Это", "Тьма"))
        assertEquals(listOf("3", "4", "2", "1"), OfflineSearch.match(data, "е", 10).map { it.ref })
    }
}
