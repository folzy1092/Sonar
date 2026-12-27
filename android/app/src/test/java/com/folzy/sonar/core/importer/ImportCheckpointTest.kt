package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

class ImportCheckpointTest {
    private val ref = "ympl:7:1000"
    private val tracks = List(135) { FakeImportBackend.yandex(it) }
    private fun source(list: List<Track>) = ImportSource(ImportHead(ServiceID.Ym, false, "Дорога", "Ян", null, list.size, ref), list)
    private fun state(list: List<Track> = tracks, checked: Int = list.size) = ImportState(
        source(list).head, list, list.mapIndexed { i, track -> if (i >= checked) null else ImportStep(i, ImportStatus.Kept, track) },
    )

    @Test
    fun persistedPageSurvivesRestartButNotAnAccountSwitchOrExplicitReset() = runBlocking {
        val dir = Files.createTempDirectory("import-checkpoint").toFile()
        try {
            val writer = ImportCheckpoint(dir, "account-A")
            val progress = state(checked = 121).applying(ImportEvent.Step(ImportStep(130, ImportStatus.Kept, tracks[130])))
            writer.record(ImportProgress(state = progress, running = true))
            val reloaded = assertNotNull(ImportCheckpoint(dir, "account-A").load())
            assertEquals(100, reloaded.completedPrefix())
            assertTrue(reloaded.steps.drop(100).all { it == null })
            assertNull(ImportCheckpoint(dir, "account-B").load())
            writer.record(ImportProgress(state = state()))
            assertEquals(135, writer.load()?.completedPrefix())
            writer.clear()
            assertNull(writer.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aChangedPageInvalidatesOnlyItsSuffixAndKeepsTheNewSourceOrder() = runBlocking {
        val next = tracks.take(55) + tracks[90] + tracks.drop(56).reversed()
        val snapshot = state(checked = 121).atPageBoundary()
        val event = snapshot.reconcile(source(next))
        assertTrue(event.sourceChanged)
        assertEquals(50, event.restored?.completedPrefix())
        assertEquals(100, snapshot.reconcile(source(tracks)).restored?.completedPrefix())
        val backend = FakeImportBackend(playlists = mapOf(ref to next))
        val importer = PlaylistImporter(backend, this)
        importer.recover(snapshot)
        val result = withTimeout(5_000) { importer.progress.first { !it.running } }
        assertTrue(result.sourceChanged)
        assertTrue(result.summary.done)
        assertEquals(next.distinctBy { it.ref }, PlaylistImport.importTracks(result.state))
        assertTrue(backend.queries.isEmpty())
    }

    @Test
    fun manualChoiceStaysSeparateFromAutomaticOnTheSameOccurrenceOnly() {
        val track = FakeImportBackend.spotify(7)
        val auto = FakeImportBackend.yandex(7)
        val manual = FakeImportBackend.soundCloud(7)
        val input = listOf(track, tracks[13], track, tracks[14])
        val snapshot = state(input, checked = 3).copy(choices = mapOf(2 to manual))
            .applying(ImportEvent.Step(ImportStep(2, ImportStatus.Found, auto))).atPageBoundary()
        val moved = assertNotNull(snapshot.reconcile(source(input.reversed())).restored)
        assertEquals(auto, moved.steps[3]?.track)
        assertEquals(manual, moved.selectedStep(3)?.track)
        assertFalse(1 in moved.choices)
        assertTrue(assertNotNull(snapshot.reconcile(source(input.drop(1))).restored).choices.isEmpty())
        val changed = input.map { if (it == track) it.copy(title = "Song7 (Radio Edit)") else it }
        assertTrue(assertNotNull(snapshot.reconcile(source(changed)).restored).choices.isEmpty())
    }
}
