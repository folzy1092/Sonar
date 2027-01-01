package com.folzy.sonar.features.search

import android.view.KeyEvent
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.SoundCloud
import com.folzy.sonar.core.providers.Yandex
import com.folzy.sonar.core.providers.YandexEditions
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchFiltersTest {
    private val track = Track("sc:7", "Море", "Маяк", durationMs = 121_000)
    private val exact = SearchFilters(year = 2024, secondsFrom = 121, secondsTo = 121, bpmFrom = 120, bpmTo = 120, key = 0)
    private val found = SearchFacts(downloaded = true, year = 2024, bpm = 120.0, key = 0)

    @Test
    fun yandexCensorRequiresAnExplicitlyNamedCleanEdition() {
        val original = track.copy(ref = "ym:1", explicit = true, available = true)
        val unmarked = original.copy(ref = "ym:2", explicit = false)
        val clean = unmarked.copy(ref = "ym:3", title = "Море (Clean)")
        assertNull(YandexEditions.cleanVersion(original, listOf(unmarked)))
        assertNull(YandexEditions.cleanVersion(original, listOf(clean.copy(durationMs = 119_000 - 1))))
        assertEquals(clean, YandexEditions.cleanVersion(original, listOf(unmarked, clean)))
    }

    @Test
    fun yandexOriginalNamedCleanAndUnknownExactCandidate() {
        val clean = track.copy(ref = "ym:1", title = "Море (Clean)", available = true,
            artists = listOf(ArtistRef("yma:1", track.artist)))
        val original = clean.copy(ref = "ym:2", title = "Море (Explicit)", explicit = true)
        val unknown = original.copy(ref = "ym:3", explicit = false)
        val wrongArtist = original.copy(artist = "Другой")
        val long = original.copy(durationMs = clean.durationMs + 2001)
        val ambiguous = original.copy(title = "Море (Clean)")
        val sameName = original.copy(artists = listOf(ArtistRef("yma:9", track.artist)))
        assertTrue(YandexEditions.needsAlternate(clean, false))
        assertFalse(YandexEditions.needsAlternate(clean, true))
        assertEquals("Маяк Море", YandexEditions.query(clean))
        assertNull(YandexEditions.originalVersion(clean, listOf(unknown, wrongArtist, long, ambiguous, sameName)))
        val unmarked = clean.copy(title = "Море")
        assertTrue(YandexEditions.needsUnmarkedProbe(unmarked))
        assertFalse(YandexEditions.needsUnmarkedProbe(unmarked.copy(ref = "ym:invalid")))
        assertNull(YandexEditions.originalVersion(unmarked, listOf(original.copy(ref = "ym:invalid"))))
        assertEquals(original, YandexEditions.originalVersion(unmarked, listOf(original)))
        assertNull(YandexEditions.originalVersion(unmarked, listOf(original.copy(ref = "ym:8"), original)))
        for (delta in listOf(1, 250, -250)) {
            val rounded = original.copy(durationMs = clean.durationMs + delta)
            assertEquals(rounded, YandexEditions.originalVersion(unmarked, listOf(rounded)))
        }
        for (delta in listOf(251, -251)) {
            assertNull(YandexEditions.originalVersion(unmarked, listOf(original.copy(durationMs = clean.durationMs + delta))))
        }
        assertEquals(original, YandexEditions.originalVersion(unmarked, listOf(original, original)))
        assertEquals(original, YandexEditions.originalVersion(unmarked, listOf(original, original.copy(coverUrl = "https://example.invalid/fixture"))))
        assertNull(YandexEditions.originalVersion(unmarked, listOf(original, original.copy(album = com.folzy.sonar.core.model.AlbumRef("ymalb:12", "Different Release")))))
        assertNull(YandexEditions.originalVersion(unmarked, listOf(original, original.copy(available = false))))
        assertNull(YandexEditions.originalVersion(unmarked, listOf(original, original.copy(explicit = false))))
        val unrelated = sameName.copy(ref = "ym:9")
        assertNull(YandexEditions.originalVersion(unmarked, listOf(original, unrelated, unrelated.copy(available = false))))
        assertNull(YandexEditions.originalVersion(original, listOf(original.copy(ref = "ym:8"))))
        assertNull(YandexEditions.originalVersion(unmarked.copy(artists = emptyList()), listOf(original)))
        assertNull(YandexEditions.originalVersion(unmarked, listOf(unknown, wrongArtist, sameName, original.copy(available = false))))
        assertFalse(YandexEditions.needsAlternate(original, false))
        assertFalse(YandexEditions.needsAlternate(clean.copy(title = "Море (Clean]"), false))
        assertNull(YandexEditions.originalVersion(clean, listOf(original.copy(available = false))))
        assertTrue(YandexEditions.originalVersion(clean, listOf(original.copy(title = "Море [Explicit]", durationMs = clean.durationMs + 2000))) != null)
        assertEquals(original, YandexEditions.preferredVersion(clean, listOf(unknown, original), false))
    }

    @Test
    fun unknownEditionMetadataLookupLimitsAndRevokes() {
        val cache = YandexEditions.LookupCache()
        val first = cache.begin("a", 1, 0) as YandexEditions.LookupCache.Admission.Probe
        assertEquals(YandexEditions.LookupCache.Admission.Unavailable, cache.begin("b", 1, 0))
        cache.finish("a", 1, first.ticket, emptyList(), 0)
        assertEquals(YandexEditions.LookupCache.Admission.Rows(emptyList()), cache.begin("a", 1, 0))
        val next = cache.begin("a", 2, 0) as YandexEditions.LookupCache.Admission.Probe
        cache.finish("a", 1, first.ticket, emptyList(), 0)
        assertEquals(YandexEditions.LookupCache.Admission.Unavailable, cache.begin("a", 2, 0))
        cache.finish("a", 2, next.ticket, null, 0)
        assertTrue(cache.begin("a", 2, 11_000_000_000L) is YandexEditions.LookupCache.Admission.Probe)
    }

    @Test
    fun boundsAreInclusiveAndUnknownValuesDoNotBecomeZero() {
        assertTrue(exact.accepts(track, found))
        assertFalse(exact.accepts(track.copy(durationMs = 121_001), found))
        assertFalse(exact.accepts(track.copy(durationMs = 120_999), found))
        assertFalse(exact.accepts(track, found.copy(bpm = 120.01)))
        assertFalse(exact.accepts(track, found.copy(bpm = 119.99)))
        assertFalse(exact.accepts(track, found.copy(key = null)))
        assertFalse(exact.accepts(track, found.copy(year = null)))
        assertFalse(exact.accepts(track.copy(releaseYear = 2000), found))
        assertFalse(SearchFilters(secondsFrom = 0).accepts(track.copy(durationMs = 0), found))
        for (bpm in listOf(null, Double.NaN, 0.0, Double.POSITIVE_INFINITY)) {
            assertFalse(SearchFilters(bpmFrom = 0).accepts(track, found.copy(bpm = bpm)))
        }
        val unknown = SearchFilters(unanalyzed = true)
        assertTrue(unknown.accepts(track, SearchFacts()))
        assertFalse(unknown.accepts(track, SearchFacts(key = 0)))
        assertFalse(unknown.accepts(track, SearchFacts(analyzed = true)))
    }

    @Test
    fun rejectedRangesAndIncompatibleChoicesCannotBeSaved() {
        for (bad in listOf(
            exact.copy(year = 8), exact.copy(key = 24), exact.copy(unanalyzed = true),
            exact.copy(bpmTo = 119), exact.copy(secondsTo = 120), exact.copy(secondsFrom = -1),
            exact.copy(localService = "other"),
        )) assertFalse(bad.valid)
    }

    @Test
    fun localSourceAndAvailabilityAreIndependentOfTheTrackIdAndYearFilters() {
        val local = SearchFilters(downloaded = true, localService = "sc")
        assertTrue(local.accepts(track, found))
        assertFalse(local.accepts(track.copy(ref = "ym:7"), found))
        assertFalse(local.accepts(track, found.copy(downloaded = false)))
        assertTrue(local.copy(downloaded = false).accepts(track, SearchFacts()))
    }

    @Test
    fun providersUseReleaseMetadataAndKeepSharedTrackFormat() {
        fun sc(date: String) = SoundCloud.parseTrack(Json.parseToJsonElement("""{"id":7,"title":"А",$date}"""))!!
        val released = sc(""""release_date":"2024-04-04"""")
        assertEquals(2024, released.releaseYear)
        assertNull(sc(""""created_at":"2024-04-04"""").releaseYear)
        assertEquals(2023, sc(""""release_year":2023""").releaseYear)
        val album = Yandex.parseTrack(Json.parseToJsonElement("""{"id":8,"title":"Б","albums":[{"year":2007}]}"""))
        assertEquals(2007, album?.releaseYear)
        assertEquals(Json.encodeToString(released.copy(releaseYear = null)), Json.encodeToString(released))
    }

    @Test
    fun savedSearchesAreDistinctAndNeverTurnALocalSearchIntoARemoteOne() {
        val request = SavedSearch("Море", Service.Yandex, SearchKind.Tracks, false, exact)
        val local = request.copy(offline = true, filters = exact.copy(localService = "sc"))
        val input = listOf(request, request, request.copy(query = "https://example.com/"), local)
        assertEquals(listOf(request, local), SavedSearch.decode(SavedSearch.encode(input)))
        assertTrue(SavedSearch.decode("not-json").isEmpty())
        assertFalse(request.available(SearchState()))
        assertTrue(request.available(SearchState(available = listOf(Service.Yandex))))
        assertFalse(local.available(SearchState(available = listOf(Service.Yandex))))
        assertTrue(local.available(SearchState(offline = true)))
    }

    @Test
    fun resultRetainsOriginalOccurrenceOfTheSecondCopy() {
        val state = SearchState(query = "Море", filters = exact,
            tracks = listOf(track.copy(durationMs = 0), track, track.copy(durationMs = 1), track))
        val shown = SearchMatching.from(state) { found }
        assertEquals(listOf(track, track), shown.displayed.tracks)
        assertEquals(listOf(1, 3), shown.original)
        assertEquals(4, state.tracks.size)
    }

    @Test
    fun keyboardActionsLeavePlainEnterForPlayback() {
        assertNull(searchShortcut(KeyEvent.KEYCODE_ENTER, false, false))
        assertEquals(SearchShortcut.Menu, searchShortcut(KeyEvent.KEYCODE_MENU, false, false))
        assertEquals(SearchShortcut.Menu, searchShortcut(KeyEvent.KEYCODE_F10, true, false))
        assertEquals(SearchShortcut.Next, searchShortcut(KeyEvent.KEYCODE_ENTER, false, true))
        assertEquals(SearchShortcut.Next, searchShortcut(KeyEvent.KEYCODE_NUMPAD_ENTER, false, true))
    }
}
