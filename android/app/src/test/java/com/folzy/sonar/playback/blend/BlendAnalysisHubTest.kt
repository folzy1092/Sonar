package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendAnalyzeDeps
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.model.Track
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

// Хаб анализа сведения (docs/BLEND.md §4) — порт `BlendAnalysisHub.swift`: запрос → состояние в `StateFlow`,
// ответ по каждому треку, сбой с причиной, пул сета, отмена, ленивая склейка и очистка — поверх фейкового хранилища.

private class FakeBackend : BlendAnalysisBackend {
    val computing = HashMap<String, CompletableDeferred<BlendAnalysis>>()
    val stored = HashMap<String, BlendAnalysis>()
    val saved = ArrayList<String>()
    val cancelled = ArrayList<String>()
    val prefetched = ArrayList<String>()
    val files = HashSet<String>()
    var cleared = 0
    val tempCleanedAt = ArrayList<Long>()

    override val deps = BlendAnalyzeDeps(
        load = { refs -> stored.filterKeys { it in refs } },
        compute = { ref ->
            try {
                computing.getOrPut(ref) { CompletableDeferred() }.await()
            } catch (e: CancellationException) {
                cancelled.add(ref)
                throw e
            }
        },
        save = { saved.add(it.ref) },
    )

    override fun hasFile(ref: String) = ref in files

    override suspend fun prefetchStitch(track: Track) {
        prefetched.add(track.ref)
    }

    override fun clear() {
        cleared += 1
    }

    override fun cleanTemp(olderThanMs: Long) {
        tempCleanedAt.add(olderThanMs)
    }

    fun finish(ref: String, loudness: Double = -10.0) {
        computing.getOrPut(ref) { CompletableDeferred() }.complete(BlendFixtures.an(ref, loudness))
    }

    fun fail(ref: String, message: String) {
        computing.getOrPut(ref) { CompletableDeferred() }.completeExceptionally(IllegalStateException(message))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BlendAnalysisHubTest {
    private fun TestScope.hub(
        backend: FakeBackend,
        mayDownload: () -> Boolean = { true },
        offline: () -> Boolean = { false },
    ) = BlendAnalysisHub(
        backend, scope = backgroundScope, mayDownload = mayDownload, isOffline = offline,
        io = StandardTestDispatcher(testScheduler),
    )

    private fun track(ref: String, durationMs: Int = 200_000) = Track(ref = ref, title = ref, artist = "a", durationMs = durationMs)

    @Test fun hundredRapidChangesKeepOnlyTheFinalPairAndRunningEditor() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)
        hub.follow("a", "b")
        val editor = hub.request("b")
        runCurrent()
        repeat(100) { hub.follow("a$it", "b$it") }
        runCurrent()
        assertEquals(listOf("a"), backend.cancelled)
        assertEquals(setOf("a", "b", "a99"), backend.computing.keys)
        backend.finish("b")
        runCurrent()
        assertEquals("b", editor.await()?.ref)
        assertTrue("b99" in backend.computing)
        hub.follow(null, null)
        runCurrent()
        assertEquals(0, hub.stats().running)
        assertEquals(0, hub.stats().waiting)
        assertEquals(listOf("b"), backend.saved)
        assertNull(hub.failure("a"))
    }

    @Test fun endingPartyAndBuilderStopsOnlyTheirOwnComputations() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)
        val replies = ArrayList<String?>()
        hub.party(listOf("held", "extra"))
        hub.requestLow("held") { replies.add(it?.ref) }
        hub.follow("held", "next")
        runCurrent()
        hub.endParty(setOf("held", "extra"))
        hub.cancel(listOf("held"))
        runCurrent()
        assertEquals(listOf("extra"), backend.cancelled)
        assertEquals(listOf<String?>(null), replies.toList())
        assertTrue("next" in backend.computing)
        backend.finish("held")
        runCurrent()
        assertEquals("held", hub.peek("held")?.ref)
        assertEquals(1, replies.size)
    }

    @Test
    fun oldMapRemainsUsableOnDeckAndRetriesAfterNetworkReturns() = runTest {
        val backend = FakeBackend()
        val old = BlendFixtures.track("sc:1")
        backend.stored[old.ref] = old
        val hub = hub(backend)
        assertNull(hub.forPlayback(old.ref))
        runCurrent()
        assertEquals(old, hub.forPlayback(old.ref))
        hub.prefetchStitch(track(old.ref))
        runCurrent()
        assertTrue(backend.prefetched.isEmpty())
        backend.fail(old.ref, "offline")
        runCurrent()
        assertEquals(old, hub.peek(old.ref))
        assertNull(hub.failure(old.ref))
        hub.forgetFailures()
        backend.computing.remove(old.ref)
        assertEquals(old, hub.forPlayback(old.ref))
        runCurrent()
        backend.finish(old.ref)
        runCurrent()
        assertEquals(com.folzy.sonar.core.blend.BLEND_ANALYSIS_VERSION, hub.peek(old.ref)?.version)
        assertEquals(listOf(old.ref), backend.saved)
    }

    @Test
    fun requestMakesPendingThenReadyAndReportsInFlows() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)
        val ticks = hub.tick.value

        val answer = hub.request("sc:1")
        runCurrent()

        assertEquals(BlendAnalysisState.PENDING, hub.state("sc:1"))
        assertNull(hub.peek("sc:1"))
        assertEquals(1, hub.stats().running)
        assertEquals(BlendAnalysisState.NONE, hub.state("sc:2"))

        backend.finish("sc:1")
        runCurrent()

        assertEquals(BlendAnalysisState.READY, hub.state("sc:1"))
        assertEquals("sc:1", hub.peek("sc:1")?.ref)
        assertEquals("sc:1", answer.await()?.ref)
        assertEquals(1, hub.stats.value.ready)
        assertEquals(listOf("sc:1"), backend.saved)
        assertTrue(hub.tick.value > ticks, "экраны получили повод перечитать")
    }

    @Test
    fun doneCallbackGetsResultPerTrack() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)
        val got = ArrayList<String?>()

        hub.requestLow("a") { got.add(it?.ref) }
        hub.requestLow("b") { got.add(it?.ref) }
        backend.finish("a")
        backend.fail("b", "boom")
        runCurrent()

        assertEquals(listOf("a", null), got.toList())
        assertEquals(BlendAnalysisState.FAILED, hub.state("b"))
        assertEquals("boom", hub.failure("b"))
    }

    @Test
    fun storedAnalysisIsNotComputed() = runTest {
        val backend = FakeBackend()
        backend.stored["sc:1"] = BlendFixtures.an("sc:1", -9.0)
        val hub = hub(backend)

        val answer = hub.request("sc:1")
        runCurrent()

        assertEquals("sc:1", answer.await()?.ref)
        assertTrue(backend.computing.isEmpty())
        assertTrue(backend.saved.isEmpty())
    }

    @Test
    fun nowRequestOvertakesPartyPool() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)

        hub.party(listOf("p1", "p2", "p3", "p4"))
        runCurrent()
        assertEquals(2, hub.stats().running, "пул считается по двое")
        hub.request("now")
        runCurrent()
        backend.finish("p1")
        runCurrent()

        assertTrue("now" in backend.computing, "заказанный сейчас стал впереди p3 и p4")
        assertTrue("p3" !in backend.computing)
    }

    @Test
    fun cancelDropsWaitingPartyOnly() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)
        val answers = ArrayList<String?>()

        for (ref in listOf("a", "b", "c", "d")) hub.requestLow(ref) { answers.add(it?.ref) }
        runCurrent()
        hub.cancel(listOf("c", "d"))
        runCurrent()

        assertEquals(listOf<String?>(null, null), answers.toList())
        assertEquals(2, hub.stats().running)
        assertEquals(BlendAnalysisState.NONE, hub.state("c"))
    }

    @Test
    fun forgetFailuresAllowsRetry() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)
        hub.request("sc:1")
        backend.fail("sc:1", "offline")
        runCurrent()
        assertEquals(BlendAnalysisState.FAILED, hub.state("sc:1"))

        hub.forgetFailures()

        assertEquals(BlendAnalysisState.NONE, hub.state("sc:1"))
        assertNull(hub.failure("sc:1"))
    }

    @Test
    fun prefetchStitchOnlyWithAnalysisAndOnlyOnce() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)
        val sc = track("sc:1")

        hub.prefetchStitch(sc)
        runCurrent()
        assertTrue(backend.prefetched.isEmpty(), "пока анализа нет, склеит сам анализ")

        hub.request("sc:1")
        backend.finish("sc:1")
        runCurrent()
        hub.prefetchStitch(sc)
        hub.prefetchStitch(sc)
        runCurrent()

        assertEquals(listOf("sc:1"), backend.prefetched, "один раз за сессию")
    }

    @Test
    fun prefetchStitchRespectsNetworkRules() = runTest {
        val backend = FakeBackend()
        var wifi = false
        var offline = false
        val hub = hub(backend, mayDownload = { wifi }, offline = { offline })
        val sc = track("sc:1")
        hub.request("sc:1")
        backend.finish("sc:1")
        runCurrent()

        hub.prefetchStitch(sc)
        offline = true
        wifi = true
        hub.prefetchStitch(sc)
        runCurrent()
        assertTrue(backend.prefetched.isEmpty(), "сотовая и офлайн не отмечают трек: попробуем, когда сеть сменится")

        offline = false
        hub.prefetchStitch(sc)
        runCurrent()
        assertEquals(listOf("sc:1"), backend.prefetched)
    }

    @Test
    fun prefetchStitchSkipsTracksWithFileOtherServicesAndMixes() = runTest {
        val backend = FakeBackend()
        backend.files.add("sc:2")
        val hub = hub(backend)
        for (ref in listOf("sc:2", "ym:3", "sc:4")) {
            hub.request(ref)
            backend.finish(ref)
        }
        runCurrent()

        hub.prefetchStitch(track("sc:2"))
        hub.prefetchStitch(track("ym:3"))
        hub.prefetchStitch(track("sc:4", durationMs = BlendAnalysisFiles.MAX_DURATION_MS + 1))
        runCurrent()

        assertTrue(backend.prefetched.isEmpty())
    }

    @Test
    fun cleanTempRunsOffThreadWithGivenMoment() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)

        hub.cleanTemp(now = 42L)
        assertTrue(backend.tempCleanedAt.isEmpty(), "не в вызывающем потоке")
        runCurrent()

        assertEquals(listOf(42L), backend.tempCleanedAt)
    }

    @Test
    fun clearResetsMemoryAndDisk() = runTest {
        val backend = FakeBackend()
        val hub = hub(backend)
        hub.request("sc:1")
        backend.finish("sc:1")
        runCurrent()
        assertNotNull(hub.peek("sc:1"))

        hub.clear()
        runCurrent()

        assertNull(hub.peek("sc:1"))
        assertEquals(1, backend.cleared)
        assertEquals(0, hub.stats().ready)
    }

    /** Хранилище как настоящее: трек берётся у хаба (`trackOf`), нет — `noTrack`. */
    private class LookupBackend(private val hubOf: () -> BlendAnalysisHub) : BlendAnalysisBackend {
        override val deps = BlendAnalyzeDeps(
            load = { emptyMap() },
            compute = { ref ->
                hubOf().trackOf(ref) ?: throw BlendAnalysisException(BlendAnalysisError.NO_TRACK)
                BlendFixtures.an(ref, -10.0)
            },
            save = { },
        )

        override fun hasFile(ref: String) = false

        override suspend fun prefetchStitch(track: Track) = Unit

        override fun clear() = Unit
    }

    @Test
    fun noTrackIsNotRememberedAndSetTracksAnalyzeWithoutService() = runTest {
        lateinit var hub: BlendAnalysisHub
        hub = BlendAnalysisHub(
            LookupBackend { hub }, scope = backgroundScope, mayDownload = { true }, isOffline = { false },
            io = StandardTestDispatcher(testScheduler),
        )
        val set = listOf(track("sc:1"), track("sc:2"))

        // сервис не запущен и лукапа ещё нет: трека нет, но навсегда в сбойные он не попадает
        assertNull(hub.request("sc:1").also { runCurrent() }.await())
        assertEquals(BlendAnalysisState.NONE, hub.state("sc:1"))
        assertEquals(0, hub.stats().failed)
        assertNull(hub.failure("sc:1"))

        // сет собран: трек находится в сете (очередь плеера пуста) и считается
        hub.trackOf = BlendAnalysisHub.lookup(queue = { emptyList() }, party = { null }, sets = { ref -> set.firstOrNull { it.ref == ref } })
        val answer = hub.request("sc:1")
        runCurrent()
        assertEquals("sc:1", answer.await()?.ref)
        assertEquals(BlendAnalysisState.READY, hub.state("sc:1"))
        hub.party(listOf("sc:2"))
        runCurrent()
        assertEquals(BlendAnalysisState.READY, hub.state("sc:2"))
    }

    @Test
    fun lookupPrefersQueueThenPartyThenSet() {
        val fromQueue = track("q")
        val lookup = BlendAnalysisHub.lookup(
            queue = { listOf(fromQueue) },
            party = { ref -> if (ref == "p") track("p") else null },
            sets = { ref -> if (ref == "s") track("s") else null },
        )
        assertEquals("q", lookup("q")?.ref)
        assertEquals("p", lookup("p")?.ref)
        assertEquals("s", lookup("s")?.ref)
        assertNull(lookup("zzz"))
    }

    @Test
    fun trackOfIsSetByPlayer() = runTest {
        val hub = hub(FakeBackend())
        assertNull(hub.trackOf("x"))
        hub.trackOf = { ref -> track(ref) }
        assertEquals("x", hub.trackOf("x")?.ref)
    }
}
