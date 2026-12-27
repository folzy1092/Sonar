package com.folzy.sonar.core.blend

import com.folzy.sonar.playback.blend.BlendAnalysisFiles
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BlendAnalysisCompatibilityTest {
    private val old = BlendFixtures.an("sc:7", -9.0).copy(
        version = 1, localLufs = null, bars = BlendBars(listOf(0.9), listOf(0.7), listOf(0.8), listOf(0.8)),
    )
    private val previous = old.copy(version = 2, bars = old.bars.copy(kicks = listOf(65535)))
    private val fresh = previous.copy(version = BLEND_ANALYSIS_VERSION, localLufs = List(200) { -9.0 },
        bars = previous.bars.copy(highAttack = listOf(0.4)))

    @Test fun v2RemainsReadableAndV3NeedsBothMeasurements() {
        assertEquals(previous, BlendAnalysis.fromJson(previous.toJson()))
        assertNull(BlendAnalysis.fromJson(fresh.copy(localLufs = emptyList()).toJson()))
        assertNull(BlendAnalysis.fromJson(fresh.copy(bars = previous.bars).toJson()))
        assertNull(BlendAnalysis.fromJson(fresh.copy(version = 4).toJson()))
    }

    @Test fun masksMustBeCompleteIntegersAndInRange() {
        assertEquals(fresh, BlendAnalysis.fromJson(fresh.toJson()))
        for (kicks in listOf(null, emptyList(), listOf(1, 0), listOf(-1), listOf(65536))) {
            assertNull(BlendAnalysis.fromJson(fresh.copy(bars = old.bars.copy(kicks = kicks)).toJson()))
        }
        assertNull(BlendAnalysis.fromJson(fresh.toJson().replace("[65535]", "[1.5]")))
        assertNull(BlendAnalysis.fromJson(fresh.copy(version = 1).toJson()))
    }

    @Test fun wrongRefAndDamagedRefreshNeverEnterCache() = runTest {
        val wrong = fresh.copy(ref = "sc:8")
        val saved = mutableListOf<BlendAnalysis>()
        for (bad in listOf(wrong, old, fresh.copy(bars = old.bars))) {
            val queue = BlendAnalyzeQueue(BlendAnalyzeDeps(
                load = { mapOf(old.ref to wrong, wrong.ref to wrong) },
                compute = { bad },
                save = { saved.add(it) },
            ), backgroundScope)
            queue.warm(listOf(old.ref))
            assertNull(queue.peek(old.ref))
            assertNull(queue.peek(wrong.ref))
            assertNull(queue.request(old.ref))
            assertTrue(saved.isEmpty())
        }
    }

    @Test fun slowWarmCannotUndoCompletedUpgrade() = runTest {
        val gate = CompletableDeferred<Unit>()
        var first = true
        val saved = mutableListOf<BlendAnalysis>()
        val queue = BlendAnalyzeQueue(BlendAnalyzeDeps(
            load = {
                if (first) {
                    first = false
                    gate.await()
                }
                mapOf(old.ref to previous)
            },
            compute = { fresh },
            save = { saved.add(it) },
        ), backgroundScope)
        val warm = launch { queue.warm(listOf(old.ref)) }
        runCurrent()
        assertEquals(fresh, queue.request(old.ref))
        gate.complete(Unit)
        warm.join()
        assertEquals(fresh, queue.peek(old.ref))
        assertEquals(listOf(fresh), saved)
    }

    @Test fun brokenV2CannotReplaceReadableV1() {
        val dir = createTempDirectory("blend-v2").toFile()
        try {
            assertTrue(BlendAnalysisFiles.write(old, dir))
            val partial = old.copy(version = 2)
            assertFalse(BlendAnalysisFiles.write(partial, dir))
            assertEquals(old, BlendAnalysisFiles.read(listOf(old.ref), dir)[old.ref])
            val file = File(dir, BlendAnalysisFiles.name(old.ref))
            for (broken in listOf(partial, old.copy(version = 3), old.copy(bars = old.bars.copy(mid = emptyList())),
                old.copy(downbeat = 4), old.copy(beatMs = 0.0), old.copy(endMs = old.durationMs + 1))) {
                file.writeText(broken.toJson())
                assertNull(BlendAnalysisFiles.read(listOf(old.ref), dir)[old.ref])
            }
            file.writeText(old.toJson().dropLast(1))
            assertNull(BlendAnalysisFiles.read(listOf(old.ref), dir)[old.ref])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedUpgradeKeepsOldMapAndCanRetry() = runTest {
        val gate = CompletableDeferred<Unit>()
        var count = 0
        val queue = BlendAnalyzeQueue(BlendAnalyzeDeps(
            load = { mapOf(old.ref to old) },
            compute = { count++; gate.await(); error("offline") },
            save = { error("no replacement") },
        ), backgroundScope)
        val first = queue.enqueue(old.ref)
        runCurrent()
        assertEquals(old, queue.peek(old.ref))
        assertTrue(queue.pending(old.ref))
        assertFalse(first.isCompleted)
        gate.complete(Unit)
        assertEquals(old, first.await())
        assertEquals(old, queue.request(old.ref))
        assertEquals(1, count)
        queue.forgetFailures()
        assertEquals(old, queue.request(old.ref))
        assertEquals(2, count)
    }
}
