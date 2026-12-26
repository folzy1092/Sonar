package com.folzy.sonar.core.importer

import com.folzy.sonar.core.importer.FakeImportBackend.Companion.soundCloud
import com.folzy.sonar.core.importer.FakeImportBackend.Companion.spotify
import com.folzy.sonar.core.importer.FakeImportBackend.Companion.yandex
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.providers.PlaylistContents
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImportReportTest {
    private val source = "sppl:private-source"

    @Test
    fun reportOnlyContainsPositionsCodesAndFlagsEvenForHostileNames() {
        val first = soundCloud(1).copy(title = "=1+1,\r\nвторая строка", artist = "@имя", url = "https://example.invalid/profile")
        val second = yandex(2)
        val state = ImportState(
            tracks = listOf(first, spotify(2), spotify(3), spotify(4), spotify(5)),
            steps = listOf(
                ImportStep(0, ImportStatus.Kept, first),
                ImportStep(1, ImportStatus.Found, second),
                ImportStep(2, ImportStatus.Missing, null),
                null,
                ImportStep(4, ImportStatus.Found, first),
            ),
            choices = mapOf(2 to first, 4 to second),
        )
        assertEquals(listOf(first, second), PlaylistImport.importTracks(state))
        assertEquals(mapOf(2 to 0, 4 to 1), state.rows().repeats)
        assertEquals(
            "row,automatic,manual,repeat_of\r\n1,kept,0,\r\n2,found,0,\r\n3,missing,1,1\r\n4,unchecked,0,\r\n5,found,1,2\r\n",
            state.reportCsv(),
        )
    }

    @Test
    fun tenThousandRowsRemainOrderedAcrossTwoHundredPages() = runBlocking {
        val tracks = List(10_000) { spotify(it) }
        val reads = AtomicInteger()
        val provider = object : ImportBackend by FakeImportBackend(order = listOf(ServiceID.Ym), playlists = mapOf(source to tracks)) {
            override suspend fun search(query: String, service: ServiceID): List<Track> {
                reads.incrementAndGet()
                return emptyList()
            }
        }
        val importer = PlaylistImporter(provider, this)
        importer.start(source)
        val done = withTimeout(20_000) { importer.progress.first { !it.running } }
        val issues = done.summary.missing
        assertEquals(10_000, issues.size)
        assertEquals(10_000, reads.get())
        val exported = done.state.reportCsv().split("\r\n")
        assertEquals(10_002, exported.size)
        assertEquals("", exported.last())
        for (offset in 0 until issues.size step ImportPage.SIZE) {
            val page = ImportPage.at(issues.size, offset)
            assertEquals(50, page.end - page.start)
            for (index in page.start until page.end) {
                assertEquals(index, issues[index])
                assertEquals("${index + 1},missing,0,", exported[index + 1])
            }
        }
        assertEquals(ImportPage(9950, 10000, 10000), ImportPage.at(10_000, Int.MAX_VALUE))
        assertEquals(ImportPage(50, 51, 51), ImportPage.at(51, 51))
        assertEquals(ImportPage(0, 50, 50), ImportPage.at(50, 50))
        assertEquals(ImportPage(0, 0, 0), ImportPage.at(0, -1))
    }

    @Test
    fun retryOnlyTouchesMissingRowsWithoutManualChoicesOrReloadingTheSource() = runTest {
        val kept = soundCloud(1)
        val picked = yandex(8)
        val tracks = listOf(kept, spotify(2), spotify(3), spotify(4))
        var loads = 0
        var ready = false
        val provider = FakeImportBackend(order = listOf(ServiceID.Ym), playlists = mapOf(source to tracks)) { query, _ ->
            when {
                query.contains("Song2") -> listOf(yandex(2))
                ready && query.contains("Song4") -> listOf(yandex(4))
                else -> emptyList()
            }
        }
        val backend = object : ImportBackend by provider {
            override suspend fun playlist(ref: String): PlaylistContents {
                loads++
                return provider.playlist(ref)
            }
        }
        val importer = PlaylistImporter(backend, this)
        importer.start(source)
        advanceUntilIdle()
        assertEquals(listOf(2, 3), importer.progress.value.summary.missing)
        val row = requireNotNull(importer.selection(2))
        assertTrue(importer.choose(row, picked))
        provider.queries.clear()
        ready = true
        importer.retryMissing()
        importer.retryMissing()
        advanceUntilIdle()
        val result = importer.progress.value
        assertEquals(1, loads)
        assertEquals(listOf(ServiceID.Ym to "Artist4 Song4"), provider.queries)
        assertEquals(4, result.summary.matched)
        assertEquals(listOf(kept, yandex(2), picked, yandex(4)), PlaylistImport.importTracks(result.state))
        assertEquals(ImportStatus.Missing, result.state.steps[2]?.status)
        assertEquals(picked, result.state.choices[2])
        assertFalse(importer.choose(row, null))
        assertTrue(importer.choose(requireNotNull(importer.selection(2)), null))
        assertEquals(listOf(2), importer.progress.value.summary.missing)
    }

    @Test
    fun cancellingTheRetryIgnoresALateReplyAndPreservesTheLastCompleteRows() = runTest {
        val gate = CompletableDeferred<Unit>()
        var retry = false
        val backend = FakeImportBackend(order = listOf(ServiceID.Ym), playlists = mapOf(source to listOf(spotify(1)))) { _, _ ->
            if (retry) withContext(NonCancellable) { gate.await(); listOf(yandex(1)) } else emptyList()
        }
        val importer = PlaylistImporter(backend, this)
        importer.start(source)
        advanceUntilIdle()
        val before = importer.progress.value
        retry = true
        importer.retryMissing()
        runCurrent()
        importer.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(before, importer.progress.value)
        importer.retryMissing()
        advanceUntilIdle()
        assertEquals(1, importer.progress.value.summary.matched)
    }

    @Test
    fun stoppedLargeImportRetainsEvenAnIncompleteBatchAndDoesNotRetryUncheckedRows() = runTest {
        val gate = CompletableDeferred<Unit>()
        val tracks = List(120) { spotify(it + 1) }
        var reads = 0
        val backend = FakeImportBackend(order = listOf(ServiceID.Ym), playlists = mapOf(source to tracks)) { _, _ ->
            if (++reads > 17) gate.await()
            emptyList()
        }
        val importer = PlaylistImporter(backend, this)
        importer.start(source)
        runCurrent()
        importer.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(17, importer.progress.value.summary.checked)
        backend.queries.clear()
        importer.retryMissing()
        advanceUntilIdle()
        assertEquals(17, backend.queries.size)
        assertNull(importer.progress.value.state.steps[17])
    }

    @Test
    fun aServiceFailureDuringRetryLeavesTheEditableReportIntact() = runTest {
        val backend = FakeImportBackend(order = listOf(ServiceID.Ym), playlists = mapOf(source to listOf(spotify(1)))) { _, _ ->
            throw IOException("private detail")
        }
        val importer = PlaylistImporter(backend, this)
        importer.start(source)
        advanceUntilIdle()
        val before = importer.progress.value.state
        importer.retryMissing()
        advanceUntilIdle()
        assertEquals(before, importer.progress.value.state)
        assertNull(importer.progress.value.error)
        assertTrue(!importer.progress.value.retryError.isNullOrEmpty())
    }

    @Test
    fun cancellingOneOfTwoImportsOfTheSameLinkOnlyResumesItsUncheckedRows() = runTest {
        val gate = CompletableDeferred<Unit>()
        val otherGate = CompletableDeferred<Unit>()
        var reads = 0
        var lastCalls = 0
        val tracks = listOf(soundCloud(1), spotify(2), spotify(4), spotify(3))
        val provider = FakeImportBackend(order = listOf(ServiceID.Ym), playlists = mapOf(source to tracks)) { query, _ ->
            when {
                query.contains("Song2") || query.contains("Song4") -> emptyList()
                ++lastCalls == 1 -> withContext(NonCancellable) {
                    gate.await()
                    listOf(yandex(30, artist = "Artist3", title = "Song3"))
                }
                lastCalls == 2 -> {
                    otherGate.await()
                    listOf(yandex(3))
                }
                else -> listOf(yandex(3))
            }
        }
        val backend = object : ImportBackend by provider {
            override suspend fun playlist(ref: String): PlaylistContents {
                reads++
                return provider.playlist(ref)
            }
        }
        val first = PlaylistImporter(backend, this, parallel = 1)
        val second = PlaylistImporter(backend, this, parallel = 1)
        first.start(source)
        runCurrent()
        second.start(source)
        runCurrent()
        val untouched = second.progress.value
        try {
            assertTrue(untouched.running)
            assertTrue(first.progress.value.running)
            first.cancel()
            assertEquals(listOf(1, 2), first.progress.value.summary.missing)
            assertNull(first.progress.value.state.steps[3])
            assertTrue(first.choose(requireNotNull(first.selection(1)), yandex(42)))
            provider.queries.clear()
            first.resumeUnchecked()
            first.resumeUnchecked()
            runCurrent()
            assertEquals(untouched, second.progress.value)
        } finally {
            gate.complete(Unit)
            otherGate.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(2, reads)
        assertEquals(listOf(ServiceID.Ym to "Artist3 Song3"), provider.queries)
        assertTrue(second.progress.value.summary.done)
        assertEquals(listOf(1, 2), second.progress.value.summary.missing)
        assertEquals(listOf(soundCloud(1), yandex(3)), PlaylistImport.importTracks(second.progress.value.state))
        assertEquals(listOf(2), first.progress.value.summary.missing)
        assertEquals(listOf(soundCloud(1), yandex(42), yandex(3)), PlaylistImport.importTracks(first.progress.value.state))
        assertTrue(first.progress.value.summary.done)
        first.resumeUnchecked()
        advanceUntilIdle()
        assertEquals(1, provider.queries.size)
    }

    @Test
    fun allRemainingNativeTracksNeedNoProviderOrderOrSearch() = runTest {
        val native = soundCloud(42)
        val provider = object : ImportBackend by FakeImportBackend() {
            override suspend fun order(): List<ServiceID> = error("unexpected network request")
        }
        val state = ImportState(
            tracks = listOf(spotify(1), native),
            steps = listOf(ImportStep(0, ImportStatus.Missing, null), null),
        )
        val events = PlaylistImport.retry(state, listOf(1), provider, 1, Journal.None).toList()
        assertEquals(listOf(ImportEvent.Step(ImportStep(1, ImportStatus.Kept, native)), ImportEvent.Finished), events)
    }
}
