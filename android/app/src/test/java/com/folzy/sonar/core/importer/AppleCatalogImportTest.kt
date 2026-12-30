package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.CatalogLink
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.*
import org.junit.Test

class AppleCatalogImportTest {
    private val url = "https://music.apple.com/us/album/demo/991"
    private val link = CatalogLink.parse(url)!!
    private val album = CatalogResponse("apple", url, true, "Demo", "Artist", null, 2, true,
        listOf(CatalogEntry("11", "Test One", "Artist", 150000),
            CatalogEntry("12", "Other", "Artist", 190000)))

    @Test fun missingExplicitMetadataPreservesExactQualifiedMatchButNotWrongServiceOrEdition() = runBlocking {
        val row = album.asSource(link).tracks.first()
        val good = Track("ym:1", row.title, row.artist, durationMs = row.durationMs, explicit = true)
        val fake = FakeImportBackend(onSearch = { _, _ ->
            listOf(good.copy(ref = "sc:1"), good.copy(ref = "ym:2", title = row.title + " (Live)"), good)
        })
        assertEquals(good, ImportMatcher.match(row, 0, listOf(ServiceID.Ym), fake).track)
        assertNull(ImportMatcher.match(row.copy(ref = "sp:old"), 0, listOf(ServiceID.Ym), fake).track)
        assertEquals(good, ImportMatcher.match(row.copy(ref = "catalog:apple-file:11"), 0, listOf(ServiceID.Ym), fake).track)
    }

    @Test fun realImportFlowDoesNotPersistMetadataRefsOrFallbackSilently() = runBlocking {
        val playable = Track("ym:124", "Test One", "Artist", durationMs = 150000)
        val fake = FakeImportBackend(order = listOf(ServiceID.Ym), onSearch = { _, _ -> listOf(playable) })
        val backend = object : ImportBackend by fake {
            override suspend fun catalog(link: CatalogLink) = album.asSource(link)
        }
        val events = PlaylistImport.events(url, backend, parallel = 1).toList()
        assertEquals(ImportEvent.Finished, events.last())
        val state = events.fold(ImportState.Empty) { s, e -> s.applying(e) }
        assertEquals(listOf(ImportStatus.Found, ImportStatus.Missing), state.steps.map { it?.status })
        assertEquals(listOf("ym:124"), PlaylistImport.importTracks(state).map { it.ref })
        assertTrue(state.tracks.all { !it.available && it.url == null && !ImportMatcher.keepsOwn(it.ref) })
        assertNull(state.head?.service)
    }

    @Test fun uiControllerCallsCatalogWithTheOwnerGuard() = runBlocking {
        var owner = true
        var orders = 0
        val backend = object : ImportBackend by FakeImportBackend() {
            override suspend fun catalog(link: CatalogLink) = album.asSource(link)
            override suspend fun order(): List<ServiceID> { orders++; return emptyList() }
        }
        val controller = PlaylistImporter(backend, this, isCurrent = { owner })
        controller.start(url)
        val p = withTimeout(3000) { controller.progress.first { !it.running && (it.error != null || it.state.head != null) } }
        assertNull(p.error)
        assertEquals(2, p.summary.checked)
        assertEquals(1, orders)

        // Even a non-cooperative provider may return its payload after a profile change.
        val changed = CompletableDeferred<Unit>()
        val switched = object : ImportBackend by backend {
            override suspend fun catalog(link: CatalogLink): ImportSource {
                owner = false
                changed.complete(Unit)
                return album.asSource(link)
            }
        }
        val other = PlaylistImporter(switched, this, isCurrent = { owner })
        other.start(url)
        changed.await()
        assertNull(other.progress.value.state.head)
        assertEquals(1, orders)
    }

    @Test fun partialListIsMarkedAndCountCannotOverwriteReportedRows() {
        val s = album.copy(total = 7, complete = false).asSource(link)
        assertFalse(s.head.complete)
        assertEquals(5, PlaylistImport.unreadCount(ImportState(s.head, s.tracks)))
        for (invalid in listOf(album.copy(provider = "vk"), album.copy(album = false), album.copy(total = 3),
            album.copy(total = 1), album.copy(source = "https://music.apple.com/us/album/other/888"),
            album.copy(tracks = listOf(CatalogEntry("ym:124", "Test", "Artist", 5)), total = 1))) {
            assertFailsWith<ServiceError> { invalid.asSource(link) }
        }
        assertNull(album.copy(coverUrl = "https://example.org/a.jpg").asSource(link).head.coverUrl)
    }

    @Test fun otherServicesDoNotIssueImportOrSearchRequests() = runBlocking {
        val fake = FakeImportBackend()
        val backend = object : ImportBackend by fake {
            override suspend fun catalog(link: CatalogLink): ImportSource = error("Unexpected catalog request")
        }
        for (u in listOf("https://deezer.com/playlist/1", "https://vk.com/music/album/-1_2")) {
            assertEquals(CATALOG_EXTERNAL, assertFailsWith<ServiceError> { PlaylistImport.source(u, backend) }.message)
        }
        assertTrue(fake.queries.isEmpty())
    }

    @Test fun cancellationReachesCatalogAndDoesNotSave() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val backend = object : ImportBackend by FakeImportBackend() {
            override suspend fun catalog(link: CatalogLink): ImportSource {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        }
        val job = launch { PlaylistImport.events(url, backend).collect { fail("Unexpected event") } }
        started.await()
        job.cancelAndJoin()
        assertTrue(cancelled.isCompleted)
    }
}
