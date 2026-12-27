package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class LibraryBatchTest {
    private val song = Track("sc:1", "Test", "Studio")
    private val row = BatchRow(song, 2)
    private val access = object : BatchAccess {
        var moods = listOf("work")
        var pin: ServiceID? = null
        var offered = listOf(ServiceID.Sc, ServiceID.Ym)
        var missing = true
        var afterLookup = {}
        var calls = 0
        var local = false
        var failure = false
        override fun tags(ref: String) = moods
        override fun source(ref: String) = pin
        override suspend fun choices(track: Track) = offered.also { afterLookup() }
        override fun saved(ref: String) = local
        override fun broken(ref: String) = missing
        override fun setTags(ref: String, tags: List<String>): Boolean {
            calls++
            if (failure) return false
            moods = tags
            return true
        }
        override fun setSource(ref: String, source: ServiceID?): Boolean { calls++; pin = source; return true }
        override fun setLocal(track: Track, save: Boolean): BatchStatus {
            calls++
            local = save
            return if (save) BatchStatus.Queued else BatchStatus.Done
        }
    }

    @Test fun previewGroupsCopiesAndNeverWrites() = runBlocking {
        assertEquals(listOf(row), LibraryBatch.rows(listOf(song, song.copy())))
        val tag = LibraryAction.Tag("run", true)
        val preview = LibraryBatch.preview(access, row, tag)
        assertEquals(listOf("run", "work"), preview.tags)
        assertEquals(0, access.calls)
        access.moods = listOf("night")
        assertEquals(BatchStatus.Changed, LibraryBatch.apply(access, preview, tag) { true })
        assertEquals(0, access.calls)
        val fresh = LibraryBatch.preview(access, row, tag)
        assertEquals(BatchStatus.Done, LibraryBatch.apply(access, fresh, tag) { true })
        assertEquals(listOf("run", "night"), access.moods)
        assertEquals(BatchStatus.Same, LibraryBatch.preview(access, row, tag).status)
        assertEquals(1, access.calls)
    }

    @Test fun ownerChangeOrStaleChoiceStopsBeforeWrite() = runBlocking {
        var active = true
        val action = LibraryAction.Source(ServiceID.Ym)
        val preview = LibraryBatch.preview(access, row, action)
        access.afterLookup = { active = false }
        assertEquals(BatchStatus.Changed, LibraryBatch.apply(access, preview, action) { active })
        access.afterLookup = { access.pin = ServiceID.Sc }
        assertEquals(BatchStatus.Changed, LibraryBatch.apply(access, preview, action) { true })
        assertEquals(0, access.calls)
    }

    @Test fun repairExcludesOriginalAndExistingPinAndRechecksAvailability() = runBlocking {
        val repair = LibraryAction.Repair
        access.offered = listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Local)
        access.pin = ServiceID.Ym
        assertEquals(BatchStatus.Missing, LibraryBatch.preview(access, row, repair).status)
        access.pin = null
        val preview = LibraryBatch.preview(access, row, repair)
        assertEquals(ServiceID.Ym, preview.source)
        access.offered = listOf(ServiceID.Sc)
        assertEquals(BatchStatus.Changed, LibraryBatch.apply(access, preview, repair) { true })
        access.offered = listOf(ServiceID.Ym)
        access.missing = false
        assertEquals(BatchStatus.Changed, LibraryBatch.apply(access, preview, repair) { true })
        assertEquals(0, access.calls)
        access.missing = true
        assertEquals(BatchStatus.Done, LibraryBatch.apply(access, preview, repair) { true })
        assertEquals(1, access.calls)
    }

    @Test fun retryLeavesSuccessfulAndQueuedRowsAlone() = runBlocking {
        val op = LibraryAction.Local(true)
        val preview = LibraryBatch.preview(access, row, op)
        assertEquals(BatchStatus.Queued, LibraryBatch.apply(access, preview, op) { true })
        val drop = LibraryAction.Local(false)
        assertEquals(BatchStatus.Done, LibraryBatch.apply(access, LibraryBatch.preview(access, row, drop), drop) { true })
        val change = LibraryAction.Tag("run", true)
        access.failure = true
        val failure = LibraryBatch.apply(access, LibraryBatch.preview(access, row, change), change) { true }
        assertEquals(listOf(BatchStatus.Failed, BatchStatus.Missing, BatchStatus.Changed),
            listOf(BatchStatus.Done, failure, BatchStatus.Missing, BatchStatus.Queued, BatchStatus.Same, BatchStatus.Changed).filter { it.retry })
        assertEquals(BatchStatus.Missing, LibraryBatch.preview(access, row.copy(track = song.copy(available = false)), op).status)
    }

    @Test fun onlyConfirmedMissingSoundCloudStreamMarksLink() {
        val error = ServiceError.http("SoundCloud", 404)
        assertTrue(RemovedTracks.isRemoved("sc:1", error))
        assertFalse(RemovedTracks.isRemoved("ym:1", error))
        listOf(403, 429, 504, 502).forEach { assertFalse(RemovedTracks.isRemoved("sc:1", ServiceError.http("SoundCloud", it))) }
        assertFalse(RemovedTracks.isRemoved("sc:1", Exception("offline")))
        assertFalse(RemovedTracks.isRemoved("sc:1", ServiceError.http("Yandex", 404)))
    }
}
