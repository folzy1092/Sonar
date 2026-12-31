package com.folzy.sonar.features.search

import android.view.KeyEvent
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.SoundCloud
import com.folzy.sonar.core.providers.Yandex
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
    fun yandexCensorSearchPreferencePreservesOtherSourcesAndOccurrenceIndices() {
        val explicit = track.copy(ref = "ym:1", explicit = true)
        val unmarked = track.copy(ref = "ym:2")
        val other = track.copy(explicit = true)
        val state = SearchState(tracks = listOf(explicit, unmarked, other, explicit))
        assertEquals(state.tracks, SearchMatching.from(state) { found }.displayed.tracks)
        val hidden = SearchMatching.from(state, true) { found }
        assertEquals(listOf(unmarked, other), hidden.displayed.tracks)
        assertEquals(listOf(1, 2), hidden.original)
        assertEquals(state.tracks, SearchMatching.from(state.copy(offline = true), true) { found }.displayed.tracks)
        assertEquals(state.tracks, SearchMatching.from(state.copy(versionLookup = true), true) { found }.displayed.tracks)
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
