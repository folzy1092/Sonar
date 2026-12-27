package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.blend.SetEnergy
import com.folzy.sonar.core.model.Track
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SetVersionsTest {
    @get:Rule val root = TemporaryFolder()
    private val access = FakeAccess()
    private val store = BlendSetStore(access) { error("Версия не должна включать Blend") }
    private val identity = SetList("playlist", "sample", itemIds = listOf("first", "second", "repeat", "end"))
    private fun track(n: Int) = Track("sc:$n", "Track $n", "A", durationMs = 310000,
        url = "https://example.invalid/private", coverUrl = "file:/private.jpg")
    private val source = listOf(track(1), track(2), track(1), track(4))
    private fun archive(server: String? = "test", account: String? = null, list: SetList = identity) =
        SetVersionFiles(root.root, server, account, list)
    private val audio = mutableMapOf<String, File>()
    private val local = BlendSetOffline(audio::get, { listOf(track(1), track(4), track(6)) }, { null })
    private fun open(rows: List<Track> = source, list: SetList = identity) {
        store.start(rows, "A", 3L, list)
        rows.map { it.ref }.distinct().forEach { access.answer(it, null) }
    }
    private suspend fun record(restore: SetVersion? = null, overlap: Double = 6.0,
        files: SetVersionFiles = archive(), active: () -> Boolean = { true }) = store.recordVersion(
        store.state.value, files, local, BlendSettings.defaults, overlap, false, restore, active) { _, _ -> null }

    @Test fun duplicateSlotsManualEnergyAndTimedOrderSurviveNewSoundAndAutomaticBackup() = runBlocking {
        open()
        store.setCurve(SetCurve.RISE)
        store.setEnergy(SetEnergy(12, 95, 38))
        store.toggle(2)
        store.setMinutes(20)
        store.forecast(store.state.value, BlendSettings.defaults, 14.0, false) { _, _ -> null }
        val first = archive().read(record(overlap = 14.0))
        assertEquals(listOf(0, 1, 2, 3), first.order)
        assertEquals(listOf(2), first.pins)
        assertEquals(listOf(12, 95, 38), first.energy)
        assertEquals(listOf(0 to 1, 1 to 2, 2 to 3), first.transitions.map { it.from to it.to })
        assertEquals("crossfade", first.transitions.first().kind)
        assertEquals(296000.0, first.transitions.first().outMs)
        assertEquals(14000.0, first.transitions.first().overlapMs)
        store.close()
        open()
        store.setCurve(SetCurve.FALL)
        store.toggle(1)
        val backup = archive().read(record(first, 1.0))
        assertTrue(backup.beforeRestore)
        assertEquals("fall", backup.curve)
        assertEquals(listOf(1), backup.pins)
        val after = store.state.value
        assertEquals(SetCurve.RISE, after.curve)
        assertEquals(SetEnergy(12, 95, 38), after.energy)
        assertEquals(setOf(2), after.pins)
        assertEquals(20, after.minutes)
        assertEquals(1_237_000.0, after.timed?.durationMs)
        assertEquals(first.order, store.result()?.rows?.map { it.slot })
        assertEquals(2, archive().entries().size)
        record(backup)
        assertEquals(setOf(1), store.state.value.pins)
        assertEquals(3, archive().entries().size)
    }

    @Test fun archivesAreSeparatedByApiUserSourceAndServiceAndContainNoPrivateLinks() = runBlocking {
        open()
        val entry = record()
        val raw = root.root.walk().single { it.extension == "json" }.readText()
        assertFalse(raw.contains("private"))
        assertEquals(entry, archive().entries().single())
        for (other in listOf(archive(account = "guest"), archive(server = "other"),
            archive(list = identity.copy(id = "another")), archive(list = identity.copy(serviceOwner = "other")),
            archive(list = identity.copy(kind = "liked")))) {
            assertTrue(other.entries().isEmpty())
            assertFails { other.read(entry) }
        }
        val selected = archive().read(entry)
        val before = store.state.value
        assertFails { record(selected, files = archive(account = "different")) }
        assertSame(before, store.state.value)
        assertFails { archive().save(selected) { true } }
        assertEquals(selected, archive().read(entry))
    }

    @Test fun changedOccurrenceOrAvailabilityBlocksRestoreEvenIfRefIsUnchanged() = runBlocking {
        open()
        val version = archive().read(record())
        val changed = identity.copy(itemIds = listOf("repeat", "second", "first", "end"))
        open(list = changed)
        val before = store.state.value
        assertFails { record(version) }
        assertSame(before, store.state.value)
        open(source.toMutableList().apply { set(3, track(4).copy(available = false)) })
        assertFails { record(version) }
        assertEquals(1, archive().entries().size)
    }

    @Test fun unreadableOrChangedReplacementIsNeverRestoredAndOriginalCanStillBeRecovered() = runBlocking {
        open()
        for (n in listOf(1, 4, 6)) audio[track(n).ref] = root.newFile("t$n").apply { writeText("audio") }
        val original = archive().read(record())
        val offer = assertNotNull(local.check(store.state.value, checkNotNull(store.result())).alternative)
        assertEquals(SetSwap.APPLIED, store.replaceOffline(store.state.value, 1, offer, local,
            BlendSettings.defaults, 6.0, false, { true }) { _, _ -> null })
        val changed = archive().read(record())
        assertEquals(1, changed.replacement?.slot)
        record(original)
        assertEquals(source, store.state.value.tracks)
        record(changed)
        assertEquals(track(6), store.state.value.tracks[1])
        record(original)
        val before = store.state.value
        audio.getValue("sc:6").appendText("altered")
        assertFails { record(changed) }
        assertSame(before, store.state.value)
        audio.getValue("sc:6").delete()
        assertFails { record(changed) }
        assertSame(before, store.state.value)
    }

    @Test fun failedBackupAndStaleOwnerLeaveCurrentDraftIntact() = runBlocking {
        open()
        val saved = archive().read(record())
        store.toggle(3)
        val before = store.state.value
        // Проверка старого архива проходит. Ошибка появляется уже на этапе записи новой версии.
        assertFails { archive().save(saved.copy(id = java.util.UUID.randomUUID().toString())) { false } }
        assertSame(before, store.state.value)
        var reads = 0
        assertFails { record(saved) { ++reads < 4 } }
        assertSame(before, store.state.value)
        assertEquals(1, archive().entries().size)
        assertFalse(root.root.walk().any { it.extension == "tmp" })
    }

    @Test fun pendingSelectionCannotRestoreAfterSwitchingSessions() = runBlocking {
        open()
        val version = archive().read(record())
        val old = store.state.value
        store.close(old.session)
        open()
        val fresh = store.state.value
        assertFails {
            store.recordVersion(old, archive(), local, BlendSettings.defaults, 6.0, false, version, { true }) { _, _ -> null }
        }
        assertSame(fresh, store.state.value)
        assertEquals(1, archive().entries().size)
        assertTrue(identity.matches(fresh.sourceCards, source))
        assertFalse(identity.matches(fresh.sourceCards, source.reversed()))
        assertFalse(identity.copy(itemIds = identity.itemIds.reversed()).matches(fresh.sourceCards, source))
    }

    @Test fun malformedOrderPinsPointsOrOnDiskDataAreRejected() = runBlocking {
        open()
        val entry = record()
        val saved = archive().read(entry)
        assertFails { saved.copy(order = listOf(0, 1, 1, 2)).validate() }
        assertFails { saved.copy(v = 2).validate() }
        assertFails { saved.copy(pins = listOf(9)).validate() }
        assertFails { saved.copy(energy = listOf(1, 2, 120)).validate() }
        assertFails { saved.copy(transitions = saved.transitions.reversed()).validate() }
        root.root.walk().single { it.extension == "json" }.writeText("broken")
        assertFails { archive().read(entry) }
        assertEquals(1, archive().entries().size)
    }

    @Test fun cutsUseRealPlannerOrUnknownWhenTrackHasNoDuration() {
        val timed = listOf("a", "b").map { TimedTrack(it, 180000.0, timedSetAnalysis(it, 120.0)) } +
            TimedTrack("c", 0.0)
        val points = BlendSetTime.points(timed, listOf(0, 1, 2), BlendSettings.defaults, 6.0) {}
        val actual = points.first()
        assertTrue(BlendKind.entries.any { it.raw == actual.kind })
        val duration = BlendSetTime.build(timed, SetCurve.FLAT, 20, BlendSettings.defaults, 6.0, order = listOf(0, 1))
        assertEquals(duration.overlapMs, actual.overlapMs)
        assertTrue(checkNotNull(actual.outMs) > 0.0)
        assertTrue(checkNotNull(actual.inMs) >= 0.0)
        assertEquals(SetTransition(1, 2, "unknown"), points.last())
    }
}
