package com.folzy.sonar.core.offline

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Test

/** Офлайн-режим (`docs/OFFLINE.md` §4): флаг из настроек, переключение, плашка, доступность. */
class OfflineModeTest {
    private class FakeStore(var value: Boolean = false) : OfflineFlagStore {
        var writes = 0

        override fun read() = value

        override fun write(isOn: Boolean) {
            value = isOn
            writes += 1
        }
    }

    private val downloaded = mutableSetOf<String>()
    private val availability = OfflineAvailability(
        isDownloaded = { it in downloaded },
        downloaded = { downloaded.map { Track(ref = it, title = it, artist = "a") } },
    )

    @Before
    fun reset() = OfflineFlag.set(false)

    @After
    fun tearDown() = OfflineFlag.set(false)

    private fun mode(store: FakeStore, suggest: Boolean = true, changes: MutableList<Boolean> = mutableListOf()) =
        OfflineMode(store, availability, suggestEnabled = { suggest }, onChanged = { changes.add(it) })

    @Test
    fun restoreRaisesFlagFromStore() {
        OfflineMode.restore(FakeStore(value = true))
        assertTrue(OfflineFlag.isOn)
        OfflineMode.restore(FakeStore(value = false))
        assertFalse(OfflineFlag.isOn)
    }

    @Test
    fun setWritesFlagAndStoreAndNotifies() {
        val store = FakeStore()
        val changes = mutableListOf<Boolean>()
        val mode = mode(store, changes = changes)
        mode.set(true)
        assertTrue(OfflineFlag.isOn && mode.isOn && store.value)
        mode.set(true)
        assertEquals(1, store.writes, "то же значение — без записи")
        mode.set(false)
        assertFalse(OfflineFlag.isOn || store.value)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun turningOnEmitsQueuePrune() {
        val mode = mode(FakeStore())
        var pruned = 0
        val replay = CoroutineScope(Dispatchers.Unconfined)
        val job = replay.launch(start = CoroutineStart.UNDISPATCHED) { mode.queuePrune.collect { pruned += 1 } }
        mode.set(true)
        mode.set(false)
        job.cancel()
        assertEquals(1, pruned)
    }

    @Test
    fun suggestionOncePerOutageAndClearedOnReturn() {
        val mode = mode(FakeStore())
        mode.networkChanged(online = false)
        assertTrue(mode.suggesting.value)
        mode.dismissSuggestion()
        mode.networkChanged(online = false)
        assertFalse(mode.suggesting.value, "та же пропажа — плашка не возвращается")
        mode.networkChanged(online = true)
        mode.networkChanged(online = false)
        assertTrue(mode.suggesting.value)
        mode.networkChanged(online = true)
        assertFalse(mode.suggesting.value)
    }

    @Test
    fun suggestionSilentWhenDisabled() {
        val mode = mode(FakeStore(), suggest = false)
        mode.networkChanged(online = false)
        assertFalse(mode.suggesting.value)
    }

    @Test
    fun filterHidesUndownloadedOnlyWhenOn() {
        downloaded += "ym:1"
        val mode = mode(FakeStore())
        val list = listOf(Track(ref = "ym:1", title = "a", artist = "a"), Track(ref = "ym:2", title = "b", artist = "b"))
        assertEquals(2, mode.filter.count(list))
        mode.set(true)
        assertEquals(listOf("ym:1"), mode.filter.tracks(list).map { it.ref })
        assertTrue(mode.isAvailable("ym:1"))
        assertFalse(mode.isAvailable("ym:2"))
    }

    @Test
    fun extraSourceCountsAsAvailable() {
        downloaded += "ym:1"
        availability.addSource(has = { it == "sc:9" }, tracks = { listOf(Track(ref = "sc:9", title = "w", artist = "w")) })
        assertTrue(availability.isAvailableOffline("sc:9"))
        assertEquals(listOf("ym:1", "sc:9"), availability.availableTracks().map { it.ref })
    }

    @Test
    fun blockedCounterResetsOnTurnOff() {
        OfflineFlag.set(true)
        OfflineFlag.noteBlocked()
        OfflineFlag.noteBlocked()
        assertEquals(2, OfflineFlag.blocked)
        OfflineFlag.set(false)
        assertEquals(0, OfflineFlag.blocked)
    }

    @Test fun offlineSearchRanksBeforeMergingDownloadedAndWaveMetadata() {
        val old = Track("1", "Океан (Live)", "Х")
        val exact = old.copy(title = "Океан")
        val sources = OfflineAvailability({ true }, { listOf(old) })
        sources.addSource({ true }) { listOf(exact) }
        val mode = OfflineMode(FakeStore(true), sources)
        assertEquals(listOf(old), mode.availableTracks)
        assertEquals(listOf(exact), mode.search("Океан") {})
    }

    @Test fun searchSkipsMissingFilesBeforeApplyingTheLimit() {
        val file = kotlin.io.path.createTempFile().toFile()
        try {
            val data = List(101) { Track("ref:$it", "Север", "А") }
            val sources = OfflineAvailability({ ref -> ref != "ref:0" || file.isFile }, { data })
            val mode = OfflineMode(FakeStore(true), sources)
            assertEquals(data.take(100), mode.search("Север") {})
            assertTrue(file.delete())
            assertEquals(data.drop(1), mode.search("Север") {})
        } finally {
            file.delete()
        }
    }
}
