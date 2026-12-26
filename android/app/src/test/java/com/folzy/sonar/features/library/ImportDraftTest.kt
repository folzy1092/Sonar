package com.folzy.sonar.features.library

import com.folzy.sonar.core.importer.FakeImportBackend
import com.folzy.sonar.core.importer.ImportBackend
import com.folzy.sonar.core.importer.ImportProgress
import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.providers.ServicePlaylistSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImportDraftTest {
    @Test fun backWhileMatchingResumesSameDraftAndDoesNotRunTheSameLinkTwice() = runTest {
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        val items = listOf(FakeImportBackend.soundCloud(1), FakeImportBackend.spotify(2))
        val backend = FakeImportBackend(playlists = mapOf("sppl:x" to items)) { _, _ ->
            reads++; gate.await(); listOf(FakeImportBackend.yandex(2))
        }
        val cache = ServiceListsCache(this, backend) { ServicePlaylistSnapshot() }
        val first = cache.import(1)
        first.start("sppl:x"); runCurrent()
        assertTrue(first.importer.progress.value.running)
        assertEquals(1, first.importer.progress.value.summary.matched)
        cache.retain(emptySet())
        val reopened = cache.import(2)
        assertSame(first, reopened)
        reopened.start(" sppl:x "); runCurrent()
        assertEquals(1, reads)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(2, reopened.importer.progress.value.summary.matched)
        assertSame(reopened, cache.import(3))
    }

    @Test fun backPreservesAManualVersionButTheNextListenerNeverSeesIt() = runTest {
        var generation = 0L
        val source = FakeImportBackend.spotify(2)
        val automatic = FakeImportBackend.yandex(2)
        val alternative = automatic.copy(ref = "ym:20", title = "Song2 (Radio Edit)")
        val backend = FakeImportBackend(playlists = mapOf("sppl:x" to listOf(source))) { _, _ ->
            listOf(automatic, alternative)
        }
        val cache = ServiceListsCache(this, backend, { generation }) { ServicePlaylistSnapshot() }
        val first = cache.import(1)
        first.start("sppl:x")
        advanceUntilIdle()
        val row = requireNotNull(first.importer.selection(0))
        assertTrue(first.importer.choose(row, alternative))
        cache.retain(emptySet())
        val reopened = cache.import(2)
        reopened.start("sppl:x")
        val state = reopened.importer.progress.value.state
        assertEquals(automatic, state.steps.single()?.track)
        assertEquals(alternative, state.selectedStep(0)?.track)
        generation++
        val fresh = cache.import(3)
        fresh.start("sppl:x")
        advanceUntilIdle()
        assertFalse(first.importer.choose(row, alternative))
        assertFalse(fresh.importer.choose(row, alternative))
        assertTrue(fresh.importer.progress.value.state.choices.isEmpty())
        assertEquals(automatic, fresh.importer.progress.value.state.selectedStep(0)?.track)
    }

    @Test fun reportPickerCannotExportANewerSnapshotOrAnotherOwnersRows() = runTest {
        var owner = 0L
        val source = FakeImportBackend.spotify(1)
        val backend = FakeImportBackend(playlists = mapOf("sppl:x" to listOf(source), "sppl:y" to listOf(source)))
        val cache = ServiceListsCache(this, backend, { owner }) { ServicePlaylistSnapshot() }
        val draft = cache.import(1)
        assertFalse(draft.requestReport())
        draft.start("sppl:x")
        assertFalse(draft.requestReport())
        advanceUntilIdle()
        assertTrue(draft.requestReport())
        assertSame(draft.importer.progress.value.state, draft.takeReport())
        assertEquals(null, draft.takeReport())

        assertTrue(draft.requestReport())
        draft.importer.retryMissing()
        advanceUntilIdle()
        assertEquals(null, draft.takeReport())
        assertTrue(draft.requestReport())
        val target = requireNotNull(draft.importer.selection(0))
        assertTrue(draft.importer.choose(target, FakeImportBackend.yandex(1)))
        assertEquals(null, draft.takeReport())

        assertTrue(draft.requestReport())
        draft.start("sppl:y")
        advanceUntilIdle()
        assertEquals(null, draft.takeReport())
        assertTrue(draft.requestReport())
        owner++
        assertEquals(null, draft.takeReport())
        assertFalse(draft.requestReport())
        assertEquals(null, cache.import(2).takeReport())
    }

    @Test fun accountChangedOffscreenRetiresOldDraftAndIgnoresDelayedRead() = runTest {
        var generation = 0L
        val source = FakeImportBackend(playlists = mapOf("scpl:a" to listOf(FakeImportBackend.soundCloud(1))))
        val gate = CompletableDeferred<Unit>()
        var orders = 0
        val backend = object : ImportBackend by source {
            override suspend fun order() = source.order().also { orders++ }
            override suspend fun playlist(ref: String): PlaylistContents = withContext(NonCancellable) {
                gate.await(); source.playlist(ref)
            }
        }
        val cache = ServiceListsCache(this, backend, { generation }) { ServicePlaylistSnapshot() }
        val a = cache.import(1); a.input.value = "private"; a.name.value = "name"
        a.start("scpl:a"); runCurrent(); cache.retain(emptySet())
        generation++ // signed out, then A again even if Compose coalesces the state emissions
        generation++
        assertFalse(a.isCurrent())
        a.start("scpl:other")
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(null, a.importer.progress.value.state.head)
        assertEquals(0, orders) // no provider lookup for the stale link on the new account
        val again = cache.import(2)
        cache.releaseOwner(0) // delayed disposal of the old composition must not erase the new account
        assertNotSame(a, again)
        assertEquals("", a.link.value); assertEquals("", a.input.value); assertEquals("", a.name.value)
        assertEquals(ImportProgress(), again.importer.progress.value)
        assertTrue(again.isCurrent())
    }

    @Test fun alreadyFoundTrackCannotBeSavedByStaleScreenButNewOwnerCanSaveOnce() = runTest {
        val dir = Files.createTempDirectory("import-owner").toFile()
        try {
            val store = PlaylistStore(File(dir, "collections.json"), writer = Executor { it.run() })
            var generation = 1L
            val backend = FakeImportBackend(playlists = mapOf("scpl:a" to listOf(FakeImportBackend.soundCloud(1))))
            val cache = ServiceListsCache(this, backend, { generation }) { ServicePlaylistSnapshot() }
            val a = cache.import(1)
            a.start("scpl:a"); advanceUntilIdle()
            assertEquals(1, a.importer.progress.value.summary.matched)
            generation++
            // Between auth change and recomposition, the old save button can still have a captured click.
            assertEquals(null, a.importer.save(store, "old owner"))
            assertTrue(store.playlists.value.isEmpty())
            val b = cache.import(2)
            b.start("scpl:a"); advanceUntilIdle()
            val id = b.importer.save(store, "new owner")?.id
            assertEquals("new owner", store.playlists.value.single().name)
            assertEquals(id, b.importer.save(store)?.id)
            assertEquals(1, store.playlists.value.size)
            val fresh = cache.import(3)
            assertEquals("", fresh.link.value)
            assertEquals(ImportProgress(), fresh.importer.progress.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun accountChangeDoesNotRecycleOpenServicePageOrCancelItsReplacement() = runTest {
        var owner = 1L
        val source = FakeImportBackend(playlists = mapOf("scpl:a" to listOf(FakeImportBackend.soundCloud(1))))
        val cache = ServiceListsCache(this, source, currentOwner = { owner }) { ServicePlaylistSnapshot() }
        val old = cache.page(3, "scpl:a")
        advanceUntilIdle()
        owner++
        val current = cache.page(3, "scpl:a")
        cache.releaseOwner(1L)
        advanceUntilIdle()
        assertNotSame(old, current)
        assertSame(current, cache.page(3, "scpl:a"))
        assertEquals(owner, current.ownerGeneration)
    }

    @Test fun closingAnUnrelatedServicePageStillCancelsItsOwnLoad() = runTest {
        val pageCancelled = CompletableDeferred<Unit>()
        val source = FakeImportBackend(playlists = mapOf("scpl:draft" to listOf(FakeImportBackend.soundCloud(3))))
        val backend = object : ImportBackend by source {
            override suspend fun playlist(ref: String): PlaylistContents {
                if (ref != "scpl:page") return source.playlist(ref)
                try { kotlinx.coroutines.awaitCancellation() } finally { pageCancelled.complete(Unit) }
            }
        }
        val cache = ServiceListsCache(this, backend) { ServicePlaylistSnapshot() }
        val page = cache.page(4, "scpl:page")
        val draft = cache.import(5)
        draft.start("scpl:draft"); runCurrent()
        cache.retain(setOf(5)); runCurrent()
        assertTrue(pageCancelled.isCompleted)
        assertSame(draft, cache.import(6))
        assertEquals(1, draft.importer.progress.value.summary.matched)
        assertNotSame(page, cache.page(7, "scpl:draft")); advanceUntilIdle()
    }

    @Test fun failedLinkCanRetryWithoutInventingASecondTask() = runTest {
        var attempts = 0
        val source = FakeImportBackend(playlists = mapOf("scpl:a" to listOf(FakeImportBackend.soundCloud(1))))
        val backend = object : ImportBackend by source {
            override suspend fun playlist(ref: String): PlaylistContents {
                if (++attempts == 1) error("offline")
                return source.playlist(ref)
            }
        }
        val cache = ServiceListsCache(this, backend) { ServicePlaylistSnapshot() }
        val draft = cache.import(1)
        draft.start("scpl:a"); advanceUntilIdle()
        assertTrue(draft.importer.progress.value.error != null)
        draft.start("scpl:a"); advanceUntilIdle()
        assertEquals(2, attempts)
        assertEquals(1, draft.importer.progress.value.summary.matched)
    }

    @Test fun explicitStopKeepsPartialAndAnotherLinkDoesNotReviveTheOldSearch() = runTest {
        val gate = CompletableDeferred<Unit>()
        val backend = FakeImportBackend(playlists = mapOf(
            "sppl:x" to listOf(FakeImportBackend.soundCloud(1), FakeImportBackend.spotify(2)),
            "scpl:y" to listOf(FakeImportBackend.soundCloud(9)),
        )) { _, _ -> withContext(NonCancellable) { gate.await(); listOf(FakeImportBackend.yandex(2)) } }
        val cache = ServiceListsCache(this, backend) { ServicePlaylistSnapshot() }
        val draft = cache.import(1)
        draft.start("sppl:x"); runCurrent()
        draft.cancel()
        assertFalse(draft.importer.progress.value.running)
        assertEquals(1, draft.importer.progress.value.summary.matched)
        cache.retain(emptySet())
        assertSame(draft, cache.import(2))
        draft.reset()
        assertEquals(ImportProgress(), draft.importer.progress.value)
        draft.start("scpl:y"); runCurrent()
        gate.complete(Unit); advanceUntilIdle()
        assertEquals("scpl:y", draft.importer.progress.value.state.head?.source)
        assertEquals(listOf("sc:9"), draft.importer.progress.value.state.tracks.map { it.ref })
    }

    @Test fun staleStopFromOldRunDoesNotCancelContinuationOfTheSameLink() = runTest {
        val gate = CompletableDeferred<Unit>()
        val backend = FakeImportBackend(playlists = mapOf(
            "sppl:x" to listOf(FakeImportBackend.soundCloud(1), FakeImportBackend.spotify(2)),
        )) { _, _ -> gate.await(); listOf(FakeImportBackend.yandex(2)) }
        val draft = ImportSession(backend, this)
        draft.start("sppl:x")
        runCurrent()
        val original = requireNotNull(draft.importer.progress.value.activeRun)
        draft.cancel(original)
        draft.importer.resumeUnchecked()
        runCurrent()
        draft.cancel(original)
        val resumed = draft.importer.progress.value
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(resumed.running)
        assertTrue(resumed.activeRun != original)
        assertEquals(2, draft.importer.progress.value.summary.matched)
    }
}
