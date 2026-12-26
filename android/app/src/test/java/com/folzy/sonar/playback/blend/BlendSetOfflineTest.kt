package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.SetEnergy
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.LocalAudio
import com.folzy.sonar.playback.LocalSources
import com.folzy.sonar.playback.localFirst
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test

class BlendSetOfflineTest {
    private val directory = Files.createTempDirectory("set-files").toFile()
    @After fun cleanup() { directory.deleteRecursively() }
    private val files = mutableMapOf<String, File>()
    private val cards = mutableListOf<Track>()
    private val maps = mutableMapOf<String, BlendAnalysis>()
    private val offline = BlendSetOffline(files::get, { cards }, maps::get)
    private val access = FakeAccess()
    private var allowPlay = false
    private val store = BlendSetStore(access) { require(allowPlay) { "changed live settings" } }
    private fun track(n: Int, seconds: Int = 180) = Track("sc:$n", "T$n", "Artist", durationMs = seconds * 1000)
    private fun local(n: Int, seconds: Int = 180, size: Int = 5, analyzed: Boolean = false): Track {
        val track = track(n, seconds)
        cards.add(track)
        files[track.ref] = File(directory, "t$n.m4a").apply { writeBytes(ByteArray(size)) }
        if (analyzed) maps[track.ref] = BlendFixtures.an(track.ref, -10.0).copy(durationMs = seconds * 1000.0, endMs = seconds * 1000.0)
        return track
    }
    private fun open(list: List<Track>) {
        store.start(list, "сет", ownerGeneration = 3)
        for (ref in list.map { it.ref }.distinct()) access.answers.getValue(ref)(maps[ref])
    }
    private fun check() = offline.check(store.state.value, requireNotNull(store.result()))
    private suspend fun replace(
        slot: Int, replacement: LocalSetTrack?, snapshot: BlendSetState = store.state.value,
        active: () -> Boolean = { true },
    ) = store.replaceOffline(snapshot, slot, replacement, offline, BlendSettings.defaults, 6.0, false, active) { _, _ -> null }
    private suspend fun forecast() {
        store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
    }

    @Test fun checksEveryOccurrenceAndCountsEachFileOnce() {
        val a = local(1, analyzed = true)
        val empty = local(2, size = 0)
        maps[empty.ref] = maps.getValue(a.ref)
        val part = local(3, seconds = 210, analyzed = true)
        maps[part.ref] = maps.getValue(part.ref).copy(durationMs = 30_000.0, endMs = 30_000.0)
        files[part.ref] = File(directory, "unfinished.part").apply { writeText("part") }
        open(listOf(a, empty, a, part))
        val result = check()
        assertEquals(4, result.total)
        assertEquals(2, result.ready)
        assertEquals(5L, result.bytes)
        assertEquals(2, result.analyzed)
        assertEquals(setOf(1, 3), result.missing.toSet())
        assertNull(result.alternative)
        files.getValue(a.ref).delete()
        assertEquals(0, check().ready)
    }

    @Test fun oneMissingOffersOnlyLocalAndPrefersAnalyzedThenClosestDurationThenRef() {
        val a = local(1)
        open(listOf(a, track(2)))
        local(3)
        local(7, 179, analyzed = true)
        val best = local(5, 181, analyzed = true)
        local(4, 180, size = 0, analyzed = true)
        local(6, 184, analyzed = true)
        assertEquals(best, check().alternative?.track)
        maps.clear()
        assertEquals("sc:3", check().alternative?.track?.ref)
        store.toggle(1)
        assertNull(check().alternative)
        assertEquals(2, access.answers.size, "проверка не запрашивает анализ у сети")
    }

    @Test fun unpinnedOfflineFilesAreRequiredAndReplacementOnlyChangesTheDraft() = runBlocking {
        val source = listOf(local(1), track(2), local(3))
        val alternative = local(4)
        open(source)
        val old = store.state.value
        val result = requireNotNull(store.result())
        assertEquals(SetIssue.UNAVAILABLE, old.issue(result, source, false, true) { it != "sc:2" })
        val offer = assertNotNull(check().alternative)
        assertSame(old, store.state.value)
        assertEquals(SetSwap.APPLIED, replace(1, offer))
        val corrected = store.state.value
        assertEquals(source[1], corrected.offlineOriginal?.second)
        assertEquals(listOf(source.first(), alternative, source.last()), corrected.tracks)
        assertEquals(3, check().ready)
        assertNull(corrected.issue(store.result(), source, false, true) { it != "sc:2" })
        assertEquals(SetIssue.ORDER, corrected.issue(store.result(), corrected.tracks, false, true) { true })
        assertEquals(SetSwap.APPLIED, replace(1, null))
        assertEquals(source, store.state.value.tracks)
        assertEquals(result.rows, store.result()?.rows)
        assertNull(store.state.value.replacedSlot)
        assertEquals(SetSwap.APPLIED, replace(1, offer))
        assertEquals(corrected.tracks, store.take()?.tracks)
    }

    @Test fun pinnedOrStaleOrEvictedReplacementDoesNotTouchTheSet() = runBlocking {
        val source = listOf(local(1), track(2))
        val alt = local(3)
        open(source)
        val old = store.state.value
        val option = assertNotNull(check().alternative)
        store.toggle(1)
        assertEquals(SetSwap.PINNED, replace(1, option))
        assertEquals(SetSwap.STALE, replace(1, option, old))
        store.toggle(1)
        assertEquals(SetSwap.STALE, replace(1, option) { false })
        files.getValue(alt.ref).delete()
        assertEquals(SetSwap.STALE, replace(1, option))
        assertEquals(source, store.state.value.tracks)
        val stale = store.state.value
        store.ownerChanged(requireNotNull(stale.session), 5)
        assertEquals(SetSwap.STALE, replace(1, option, stale))
        assertFalse(store.save { error("stale save") })
    }

    @Test fun explicitAliasReplacementOpensTheCheckedFileAndPrefersDownloadOverWave() = runBlocking {
        val original = track(3)
        val alias = original.copy(ref = "ym:77")
        val second = local(2, size = 10)
        val file = File(directory, "ym-77.mp3").apply { writeBytes(ByteArray(25)) }
        val wave = File(directory, "wave-77.mp3").apply { writeBytes(ByteArray(80)) }
        files[alias.ref] = file
        cards.add(alias)
        val sources = object : LocalSources {
            override fun downloaded(ref: String) = files[ref]?.let { LocalAudio(it, "download") }
            override fun waveCached(ref: String) = if (ref == alias.ref) LocalAudio(wave, "wave") else null
        }
        open(listOf(original, second))
        val before = check()
        assertEquals(listOf(0), before.missing)
        assertEquals(10L, before.bytes)
        assertEquals(alias, assertNotNull(before.alternative).track)
        assertEquals(SetSwap.APPLIED, replace(0, before.alternative))
        assertEquals(35L, check().bytes)
        val player = object : BlendSetPlayer {
            var queue = emptyList<Track>()
            override fun play(list: List<Track>, at: Int, context: String) { queue = list }
        }
        allowPlay = true
        store.play(player)
        assertEquals(listOf(alias, second), player.queue)
        val resolve = localFirst({ _, _, _, _ -> error("network") }, sources, isOffline = { true })
        val loaded = player.queue.map { resolve(it, false, false, false).url }
        assertEquals(listOf(file, files.getValue(second.ref)).map { it.toURI().toString() }, loaded)
    }

    @Test fun timedSwapRecalculatesOnlyTheShownOrderAndKeepsPins() = runBlocking {
        open(listOf(track(0)) + (1..8).map { local(it) })
        store.setMinutes(20)
        forecast()
        store.toggle(1)
        val before = store.state.value
        val original = requireNotNull(before.timed)
        local(10, 800)
        assertEquals(SetSwap.TOO_LONG, replace(0, check().alternative))
        assertSame(before, store.state.value)
        val shorter = local(11, 60)
        val replacement = assertNotNull(check().alternative)
        assertEquals(shorter, replacement.track)
        assertEquals(SetSwap.APPLIED, replace(0, replacement))
        val after = requireNotNull(store.state.value.timed)
        assertEquals(original.result.rows.map { it.slot }, after.result.rows.map { it.slot })
        assertEquals(original.durationMs - 120_000, after.durationMs)
        assertEquals(setOf(1), store.state.value.pins)
        store.setMinutes(45)
        forecast()
        store.setEnergy(SetEnergy(0, 100, 0))
        forecast()
        assertEquals(shorter, store.state.value.tracks.first())
        assertTrue(check().missing.isEmpty())
        assertEquals(SetSwap.APPLIED, replace(0, null))
        assertEquals(track(0), store.state.value.tracks.first())
    }
}
