package com.folzy.sonar.core.search

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.search.Autocomplete.Suggestion
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** Подсказка-дописывание в поиске — те же случаи, что `AutocompleteTests.swift` и Windows `autocomplete.test.ts`. */
class AutocompleteTest {
    private fun track(title: String, vararg artists: String) = Track(
        ref = "sc:$title",
        title = title,
        artist = artists.joinToString(", "),
        artists = artists.map { ArtistRef("sca:${it.lowercase()}", it) },
    )

    // кандидаты

    @Test
    fun likedArtistsByLikeCountThenOrder() {
        val liked = listOf(
            track("a", "Onda Andar"), track("b", "Lil Peep"), track("c", "Lil Peep", "Onda Andar"),
            track("d", "Lil Peep"), track("e", "Burial"),
        )
        assertEquals(listOf("Lil Peep", "Onda Andar", "Burial"), Autocomplete.likedArtists(liked))
    }

    @Test
    fun artistStringWhenNoArtistList() {
        val only = track("t", "Mareux").copy(artists = emptyList())
        assertEquals(listOf("Mareux"), Autocomplete.likedArtists(listOf(only)))
    }

    @Test
    fun priorityLikedThenHistoryThenRecentWithoutDupes() {
        val list = Autocomplete.candidates(
            liked = listOf(track("x", "Onda Andar")),
            history = listOf("onda andar", "Onyx", "Night Drive"),
            recent = listOf(track("Opal", "Four Tet")),
        )
        assertEquals(listOf("Onda Andar", "Onyx", "Night Drive", "Four Tet", "Opal"), list)
    }

    @Test
    fun skipsEmptyAndTooLong() {
        val long = "L".repeat(Autocomplete.MAX_CANDIDATE + 1)
        assertEquals(listOf("Lo"), Autocomplete.candidates(emptyList(), listOf("  ", long, "Lo"), emptyList()))
    }

    @Test
    fun emptySourcesGiveNoHint() {
        assertEquals(emptyList(), Autocomplete.candidates(emptyList(), emptyList(), emptyList()))
        assertNull(Autocomplete.suggest(emptyList(), "onda"))
    }

    // подсказка

    private val list = listOf("Onda Andar", "Lil Peep", "Onyx", "Лето")

    @Test
    fun firstByPriorityWins() {
        assertEquals("Onda Andar", Autocomplete.suggest(list, "On")?.full)
        assertEquals("Onyx", Autocomplete.suggest(list, "Ony")?.full)
    }

    @Test
    fun caseInsensitiveTailKeepsOriginalCase() {
        assertEquals(Suggestion("Onda Andar", " Andar", false), Autocomplete.suggest(list, "onda"))
        assertEquals(Suggestion("Onda Andar", "ndar", false), Autocomplete.suggest(list, "ONDA A"))
    }

    @Test
    fun onlyPrefixOfWholeString() {
        assertNull(Autocomplete.suggest(list, "peep"))
    }

    @Test
    fun needsTwoCharacters() {
        assertNull(Autocomplete.suggest(list, "O"))
        assertNull(Autocomplete.suggest(list, " O"))
    }

    @Test
    fun fullyTypedHasNothingToAdd() {
        assertNull(Autocomplete.suggest(list, "onyx"))
    }

    @Test
    fun russianLayoutInsteadOfEnglish() {
        assertEquals(Suggestion("Onda Andar", "", true), Autocomplete.suggest(list, "щтвф"))
        assertEquals("Onda Andar", Autocomplete.suggest(list, "ЩТВФ")?.full)
    }

    @Test
    fun ukrainianLayout() {
        assertEquals(Suggestion("Sigur Ros", "", true), Autocomplete.suggest(listOf("Sigur Ros"), "іш"))
    }

    @Test
    fun englishLayoutInsteadOfRussian() {
        assertEquals("Лето", Autocomplete.suggest(list, "ktn")?.full)
    }

    @Test
    fun directMatchBeatsLayout() {
        assertEquals("Kto", Autocomplete.suggest(listOf("Лил", "Kto"), "kt")?.full)
    }

    // раскладка

    @Test
    fun layoutTables() {
        assertEquals("привет", Autocomplete.Layout.enToRu("ghbdtn"))
        assertEquals("ёлка", Autocomplete.Layout.enToRu("`krf"))
        assertEquals("привіт", Autocomplete.Layout.enToUk("ghbdsn"))
        assertEquals("hello", Autocomplete.Layout.cyrToEn("руддщ"))
        assertEquals("s]'", Autocomplete.Layout.cyrToEn("іїє"))
        assertEquals("u", Autocomplete.Layout.cyrToEn("ґ"))
        assertEquals("до 2077", Autocomplete.Layout.enToRu("lj 2077"))
    }
}
