package com.folzy.sonar.core.blend

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

// Очередь анализа (docs/BLEND.md §4.1) — порт `ios/SonarTests/BlendAnalyzeQueueTests.swift`
// ↔ `windows/src/player/blend/analyze-queue.test.ts`; менять во всех местах: два одновременно, «сейчас» раньше
// вечеринки, без двойного счёта, база раньше расчёта, упавшие не долбим, очистка сбрасывает память.
// Плюс то, чего нет в Swift-версии: отмена очереди и отмена ожидающего.

private class Fail(message: String) : Exception(message)

/** Расчёт, который завершается вручную: видно, сколько идёт одновременно и в каком порядке. */
private class Manual(var stored: Map<String, BlendAnalysis> = emptyMap()) {
    val started = ArrayList<String>()
    val saved = ArrayList<BlendAnalysis>()
    val cancelled = ArrayList<String>()
    private val pending = HashMap<String, CompletableDeferred<BlendAnalysis>>()

    val deps = BlendAnalyzeDeps(
        load = { refs -> stored.filterKeys { it in refs } },
        compute = { ref ->
            started.add(ref)
            val d = CompletableDeferred<BlendAnalysis>()
            pending[ref] = d
            try {
                d.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled.add(ref)
                throw e
            }
        },
        save = { saved.add(it) },
    )

    fun ok(ref: String) {
        pending.remove(ref)!!.complete(result(ref))
    }

    fun fail(ref: String, message: String) {
        pending.remove(ref)!!.completeExceptionally(Fail(message))
    }
}

private fun result(ref: String, version: Int = BLEND_ANALYSIS_VERSION): BlendAnalysis {
    val a = BlendFixtures.an(ref, -10.0)
    return if (version == BLEND_ANALYSIS_VERSION) a else a.copy(version = version, localLufs = null,
        bars = a.bars.copy(kicks = if (version == 1) null else emptyList(), highAttack = null))
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.queue(
    m: Manual,
    concurrency: Int = BlendAnalyzeQueue.DEFAULT_CONCURRENCY,
    onChange: () -> Unit = {},
): BlendAnalyzeQueue = BlendAnalyzeQueue(m.deps, backgroundScope, concurrency, onChange)

@OptIn(ExperimentalCoroutinesApi::class)
class BlendAnalyzeQueueTest {
    @Test
    fun twoAtOnceAndNowBeforeParty() = runTest {
        val m = Manual()
        val q = queue(m)
        q.enqueue("p1", BlendAnalyzePriority.PARTY)
        q.enqueue("p2", BlendAnalyzePriority.PARTY)
        q.enqueue("p3", BlendAnalyzePriority.PARTY)
        q.enqueue("n1", BlendAnalyzePriority.NOW)
        runCurrent()
        assertEquals(listOf("p1", "p2"), m.started)
        m.ok("p1")
        runCurrent()
        assertEquals(listOf("p1", "p2", "n1"), m.started)
        assertEquals(BlendAnalyzeStats(ready = 1, waiting = 1, running = 2, failed = 0, computed = 1), q.stats())
    }

    @Test
    fun sameTrackOnceAndPartyPromotedToNow() = runTest {
        val m = Manual()
        val q = queue(m, concurrency = 1)
        q.enqueue("a")
        q.enqueue("p", BlendAnalyzePriority.PARTY)
        q.enqueue("b", BlendAnalyzePriority.PARTY)
        val first = async { q.request("b", BlendAnalyzePriority.NOW) }
        val second = async { q.request("b", BlendAnalyzePriority.PARTY) }
        runCurrent()
        m.ok("a")
        runCurrent()
        assertEquals(listOf("a", "b"), m.started)
        m.ok("b")
        runCurrent()
        val got = listOf(first.await(), second.await())
        assertEquals("b", got[0]?.ref)
        assertEquals(got[0], got[1])
        assertEquals(listOf("a", "b", "p"), m.started)
    }

    @Test
    fun storedSameVersionSkipsComputeOldVersionRecomputes() = runTest {
        val m = Manual(mapOf("a" to result("a"), "old" to result("old", BLEND_ANALYSIS_VERSION - 1)))
        val q = queue(m)
        val hit = async { q.request("a") }
        runCurrent()
        assertEquals("a", hit.await()?.ref)
        assertTrue(m.started.isEmpty())
        val fresh = async { q.request("old") }
        runCurrent()
        assertEquals(result("old", BLEND_ANALYSIS_VERSION - 1), q.peek("old"))
        assertTrue(q.pending("old"))
        m.ok("old")
        runCurrent()
        assertEquals(BLEND_ANALYSIS_VERSION, fresh.await()?.version)
        assertEquals(listOf(result("old")), m.saved)
        assertEquals(result("old"), q.peek("old"))
    }

    @Test
    fun noTrackFailureIsNotRemembered() = runTest {
        val m = Manual()
        val q = queue(m)
        val first = async { q.request("x") }
        runCurrent()
        m.fail("x", BlendAnalyzeQueue.NO_TRACK_FAILURE)
        runCurrent()
        assertNull(first.await())
        assertNull(q.failure("x"))
        assertEquals(BlendAnalysisState.NONE, q.state("x"))
        // повтор разрешён: трек мог появиться
        q.enqueue("x")
        runCurrent()
        assertEquals(2, m.started.size)
        m.ok("x")
        runCurrent()
        assertEquals(BlendAnalysisState.READY, q.state("x"))
    }

    @Test
    fun failureRememberedUntilForget() = runTest {
        val m = Manual()
        var changes = 0
        val q = queue(m) { changes += 1 }
        val first = async { q.request("x") }
        runCurrent()
        m.fail("x", "offline")
        runCurrent()
        assertNull(first.await())
        assertEquals("offline", q.failure("x"))
        assertEquals(BlendAnalysisState.FAILED, q.state("x"))
        assertNull(q.request("x"))
        assertEquals(1, m.started.size)
        q.forgetFailures()
        assertNull(q.failure("x"))
        q.enqueue("x")
        runCurrent()
        assertEquals(2, m.started.size)
        assertTrue(changes > 0)
    }

    @Test
    fun warmLoadsSupportedVersionsAndNextRequestUpdatesOnlyPreviousMap() = runTest {
        val m = Manual(mapOf("a" to result("a"), "old" to result("old", 1), "unknown" to result("unknown", 0)))
        val q = queue(m)
        q.warm(listOf("a", "old", "unknown", "none"))
        assertNotNull(q.peek("a"))
        assertEquals(result("old", 1), q.peek("old"))
        assertNull(q.peek("unknown"))
        assertTrue(m.started.isEmpty())
        val first = q.enqueue("old")
        val second = q.enqueue("old")
        runCurrent()
        assertEquals(listOf("old"), m.started)
        m.ok("old")
        assertEquals(result("old"), first.await())
        assertEquals(result("old"), second.await())
        assertEquals(result("old"), q.peek("old"))
    }

    @Test
    fun resetDropsWaitersAndRunningWritesNothing() = runTest {
        val m = Manual()
        val q = queue(m, concurrency = 1)
        val running = async { q.request("a") }
        val waiting = async { q.request("b") }
        runCurrent()
        q.reset()
        runCurrent()
        assertNull(waiting.await())
        m.ok("a")
        runCurrent()
        assertNull(running.await())
        assertNull(q.peek("a"))
        assertTrue(m.saved.isEmpty())
        assertEquals(false, q.pending("a"))
    }

    @Test
    fun cancelDropsOnlyWaitingPartyJobs() = runTest {
        val m = Manual()
        val q = queue(m, concurrency = 1)
        q.enqueue("run", BlendAnalyzePriority.PARTY)
        val queuedParty = q.enqueue("p", BlendAnalyzePriority.PARTY)
        val promoted = q.enqueue("n", BlendAnalyzePriority.PARTY)
        q.enqueue("n", BlendAnalyzePriority.NOW)
        runCurrent()
        q.cancel(setOf("run", "p", "n"))
        runCurrent()
        assertNull(queuedParty.await())
        assertEquals(BlendAnalysisState.PENDING, q.state("run"))
        assertEquals(BlendAnalysisState.PENDING, q.state("n"))
        assertEquals(false, promoted.isCompleted)
    }

    @Test
    fun cancellingOneWaiterDoesNotStopTheJob() = runTest {
        val m = Manual()
        val q = queue(m)
        val impatient = async { q.request("a") }
        val patient = async { q.request("a") }
        runCurrent()
        impatient.cancel()
        m.ok("a")
        runCurrent()
        assertEquals("a", patient.await()?.ref)
        assertEquals(result("a"), q.peek("a"))
    }

    @Test
    fun closingQueueCancelsRunningAndReleasesWaiters() = runTest {
        val m = Manual()
        val q = queue(m, concurrency = 1)
        val running = async { q.request("a") }
        val waiting = async { q.request("b") }
        runCurrent()
        q.close()
        runCurrent()
        assertNull(running.await())
        assertNull(waiting.await())
        assertEquals(listOf("a"), m.cancelled)
        assertEquals(false, q.pending("a"))
        assertEquals(false, q.pending("b"))
        assertNull(q.request("c"))
        assertEquals(listOf("a"), m.started)
    }

    @Test
    fun cancellingParentScopeStopsTheQueue() = runTest {
        val m = Manual()
        val parent = CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job())
        val q = BlendAnalyzeQueue(m.deps, parent, 1)
        val running = async { q.request("a") }
        val waiting = async { q.request("b") }
        runCurrent()
        parent.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        runCurrent()
        assertNull(running.await())
        assertNull(waiting.await())
        assertEquals(listOf("a"), m.cancelled)
    }
}
