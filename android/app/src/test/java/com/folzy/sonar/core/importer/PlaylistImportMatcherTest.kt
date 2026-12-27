package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.providers.TrackMatch
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Те же случаи, что `ios/SonarTests/PlaylistImportTests.swift` для `ImportMatcher`: свой трек не ищем, пара — по порядку сервисов. */
class PlaylistImportMatcherTest {
    private val order = listOf(ServiceID.Sc, ServiceID.Ym)
    private val longTitle = "Everything We Shared Underneath The Northern Lights"

    private fun picked(title: String, other: String, sourceExplicit: Boolean = false, otherExplicit: Boolean = false) = runBlocking {
        val track = Track(ref = "sp:10", artist = "Artist", title = title, durationMs = 180_000, explicit = sourceExplicit)
        val candidate = track.copy(ref = "ym:20", title = other, explicit = otherExplicit)
        val backend = FakeImportBackend(onSearch = { _, _ -> listOf(candidate) })
        ImportMatcher.match(track, 0, listOf(ServiceID.Ym), backend).track
    }

    @Test
    fun commonImportVersionPairs() {
        for (row in java.io.File("../../docs/fixtures/import-versions.tsv").readLines()) {
            val (source, candidate, expected) = row.split('\t')
            assertEquals(expected == "1", picked(source, candidate) != null, row)
        }
    }

    @Test
    fun cleanDoesNotMatchAnUnlabelledCopyWithTheSameDuration() {
        assertNull(picked("Colours (Clean)", "Colours"))
        assertNull(picked("Colours (Clean)", "Colours (Explicit)"))
        assertNull(picked("Colours (Explicit)", "Colours"))
        assertEquals("ym:20", picked("Colours (Clean)", "COLOURS [Clean]")?.ref)
    }

    @Test
    fun explicitFlagMismatchIsNotAnAutomaticChoice() {
        assertNull(picked("Colours", "Colours", true, false))
        assertNull(picked("Colours", "Colours", false, true))
        assertEquals("ym:20", picked("Colours", "Colours", true, true)?.ref)
    }

    @Test
    fun radioEditIsNotAnUnqualifiedEditEvenForALongTitle() {
        assertNull(picked("$longTitle (Radio Edit)", "$longTitle (Edit)"))
        assertNull(picked("$longTitle (RadioEdit)", "$longTitle (Edit)"))
        assertEquals("ym:20", picked("Colours (Radio Edit)", "Colours - RadioEdit")?.ref)
    }

    @Test
    fun distinctLiveVenuesAndRemixersAreNotTypos() {
        assertNull(picked("$longTitle (Live at Oslo)", "$longTitle (Live at Oslu)"))
        assertNull(picked("$longTitle (Alan Remix)", "$longTitle (Alex Remix)"))
        assertNull(picked("Live (Official Alan Remix)", "Live (Official Alex Remix)"))
        assertNull(picked("Live", ""))
        assertEquals("ym:20", picked("Live", "LIVE")?.ref)
        assertEquals("ym:20", picked("Colours (Live at Oslo)", "COLOURS - LIVE AT OSLO")?.ref)
        assertEquals("ym:20", picked("Colours (Alan Remix)", "COLOURS [Alan remix]")?.ref)
    }

    @Test
    fun aWrongFirstChoiceDoesNotHideALaterExactMatch() = runBlocking {
        val source = FakeImportBackend.spotify(1).copy(explicit = true)
        val correct = source.copy(ref = "ym:2")
        val wrong = source.copy(ref = "ym:1", explicit = false)
        val backend = FakeImportBackend(onSearch = { _, _ -> listOf(wrong, correct) })
        val step = ImportMatcher.match(source, 0, listOf(ServiceID.Ym), backend)
        assertEquals(correct, step.track)
    }

    @Test
    fun ownPlayingServicesAreKeptWithoutSearch() {
        assertTrue(ImportMatcher.keepsOwn("sc:1"))
        assertTrue(ImportMatcher.keepsOwn("ym:1"))
        assertTrue(ImportMatcher.keepsOwn("yt:abc"))
    }

    @Test
    fun spotifyLocalAlbumsAndUnknownRefsAreNotKept() {
        assertFalse(ImportMatcher.keepsOwn("sp:1"))
        assertFalse(ImportMatcher.keepsOwn("local:1"))
        assertFalse(ImportMatcher.keepsOwn("vk:1"))
        assertFalse(ImportMatcher.keepsOwn("scalb:1"))
        assertFalse(ImportMatcher.keepsOwn("zz:1"))
    }

    @Test
    fun ownServiceIsOnlyForTracks() {
        assertEquals(ServiceID.Ym, ImportMatcher.ownService("ym:5"))
        assertNull(ImportMatcher.ownService("ymalb:5"))
        assertNull(ImportMatcher.ownService("zz:5"))
    }

    @Test
    fun searchSkipsServiceOfTheTrackItself() {
        assertEquals(listOf(ServiceID.Sc), ImportMatcher.services(FakeImportBackend.yandex(1), order))
        assertEquals(order, ImportMatcher.services(FakeImportBackend.spotify(1), order))
        assertEquals(order, ImportMatcher.services(Track(ref = "zz:1", title = "t", artist = "a"), order))
    }

    @Test
    fun keptTrackNeverHitsSearch() = runBlocking {
        val backend = FakeImportBackend()
        val track = FakeImportBackend.soundCloud(1)

        val step = ImportMatcher.match(track, 3, order, backend)

        assertEquals(ImportStep(3, ImportStatus.Kept, track), step)
        assertTrue(backend.queries.isEmpty())
    }

    @Test
    fun spotifyTrackIsFoundInFirstServiceThatHasIt() = runBlocking {
        val twin = FakeImportBackend.yandex(9, artist = "Artist1", title = "Song1")
        val backend = FakeImportBackend(onSearch = { _, service -> if (service == ServiceID.Ym) listOf(twin) else emptyList() })

        val step = ImportMatcher.match(FakeImportBackend.spotify(1), 0, order, backend)

        assertEquals(ImportStep(0, ImportStatus.Found, twin), step)
        // сначала SoundCloud (пусто, до двух запросов), потом Яндекс
        assertEquals(ServiceID.Sc, backend.queries.first().first)
        assertEquals(ServiceID.Ym, backend.queries.last().first)
    }

    @Test
    fun otherVersionOfTheSongIsNotAPair() = runBlocking {
        val remix = FakeImportBackend.yandex(9, artist = "Artist1", title = "Song1 (Remix)")
        val backend = FakeImportBackend(onSearch = { _, _ -> listOf(remix) })

        val step = ImportMatcher.match(FakeImportBackend.spotify(1), 0, order, backend)

        assertEquals(ImportStatus.Missing, step.status)
        assertNull(step.track)
    }

    @Test
    fun durationFarOffIsNotAPair() = runBlocking {
        val long = FakeImportBackend.yandex(9, artist = "Artist1", title = "Song1", durationMs = 260_000)
        val backend = FakeImportBackend(onSearch = { _, _ -> listOf(long) })

        assertEquals(ImportStatus.Missing, ImportMatcher.match(FakeImportBackend.spotify(1), 0, order, backend).status)
    }

    @Test
    fun unavailableCandidateIsNotAPair() = runBlocking {
        val gone = FakeImportBackend.yandex(9, artist = "Artist1", title = "Song1").copy(available = false)
        val backend = FakeImportBackend(onSearch = { _, _ -> listOf(gone) })

        assertEquals(ImportStatus.Missing, ImportMatcher.match(FakeImportBackend.spotify(1), 0, order, backend).status)
    }

    @Test
    fun failureOfOneServiceFallsThroughToTheNextAndIsLogged() = runBlocking {
        val twin = FakeImportBackend.yandex(9, artist = "Artist1", title = "Song1")
        val backend = FakeImportBackend(
            onSearch = { _, service -> if (service == ServiceID.Sc) throw IOException("нет сети") else listOf(twin) },
        )
        val warnings = mutableListOf<String>()
        val journal = object : Journal {
            override fun note(text: String) = Unit

            override fun warn(text: String) {
                warnings += text
            }
        }

        val step = ImportMatcher.match(FakeImportBackend.spotify(1), 0, order, backend, journal)

        assertEquals(ImportStatus.Found, step.status)
        assertEquals(listOf("[import] поиск в SoundCloud: нет сети"), warnings)
    }

    @Test
    fun cancellationIsNotSwallowed() {
        val backend = FakeImportBackend(onSearch = { _, _ -> throw CancellationException("стоп") })
        assertFailsWith<CancellationException> {
            runBlocking { ImportMatcher.match(FakeImportBackend.spotify(1), 0, order, backend) }
        }
    }

    @Test
    fun twinStopsAtFirstQueryThatMatches() = runBlocking {
        val twin = FakeImportBackend.yandex(9, artist = "Artist1", title = "Song1")
        val backend = FakeImportBackend(onSearch = { _, _ -> listOf(twin) })

        val found = ImportMatcher.twin(TrackMatch.from(FakeImportBackend.spotify(1)), ServiceID.Ym, backend)

        assertEquals(twin, found)
        assertEquals(1, backend.queries.size)
    }
}
