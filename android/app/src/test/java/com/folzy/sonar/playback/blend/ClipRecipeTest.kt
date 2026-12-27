package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.features.player.blend.ClipDraft
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.playback.QueueOrigins
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class ClipRecipeTest {
    private val a = BlendFixtures.track("a", bpm = 120.0).copy(durationMs = 120000.0)
    private val b = a.copy(ref = "b")
    private fun edit(i: Int = 0): ClipEdit {
        val kind = listOf(BlendKind.BASS, BlendKind.SMOOTH, BlendKind.FILTER)[i]
        val plan = BlendFixtures.planOf(kind).copy(bars = 8, sync = i != 1, outMs = 84000.0,
            endAMs = 100000.0, inMs = 0.0, inAtBar = 0, tempoA = if (i == 0) 120.0 else 120.125,
            tempoB = 120.0, beatRatio = 1.0, shift = 0.0, gainDb = if (i == 0) 0.0 else -1.25,
            bassSwapBar = if (i == 0) 4.0 else null, cutInMs = 0.0, cutOutMs = 0.0, vocalPickup = null)
        return checkNotNull(ClipEdit.create(plan, a, b))
    }

    @Test fun sharedVectors() {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "shared/studio/recipes.json") }.first { it.isFile }
        val cases = Json.parseToJsonElement(file.readText()).jsonArray
        assertEquals(3, cases.size)
        cases.forEachIndexed { i, vector ->
            val e = edit(i)
            fun value(k: String) = vector.jsonObject.getValue(k).jsonPrimitive.content
            fun mark(k: String) = vector.jsonObject.getValue("markers").jsonObject.getValue(k).jsonPrimitive.double
            fun digest(key: String) = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value(key).toByteArray()).joinToString("") { "%02x".format(it) }
            val id = ClipRecipe.edition(e, digest("first"), digest("second"))
            val raw = value("code")
            val marks = ClipMarkers(mark("start"), mark("end"), mark("swap"))
            assertEquals(marks, ClipRecipe.parse(raw, e, id))
            val copy = ClipRecipe.export(e, marks, id)
            assertNotEquals(raw, copy)
            assertEquals(marks, ClipRecipe.parse(copy, e, id))
            val clip = e.renderPlan(marks)
            assertEquals(84000 + marks.start * 500, clip.points[1].firstMs, 0.001)
            assertEquals(84000 + marks.end * 500, clip.points.last().firstMs, 0.001)
            assertEquals(12000 * 24, clip.cue)
            val reverse = ClipRecipe.edition(e, digest("second"), digest("first"))
            assertFails { ClipRecipe.parse(raw, e, reverse) }
            for (bad in listOf(raw.replace("version\":1", "version\":2"), raw.replaceFirst("{", "{\"extra\":1,"),
                raw.replaceFirst("{", "{\"version\":1,"), " ".repeat(257) + raw, raw.replace("swap\":", "swap\":9"))) {
                assertFails { ClipRecipe.parse(bad, e, id) }
            }
        }
    }

    @Test fun bassNearBothEndsHasNoInstantaneousGainOrEqJump() {
        val e = edit()
        for (swap in listOf(1.0, 1.015625, 30.984375, 31.0)) {
            val clip = e.renderPlan(e.original.copy(swap = swap))
            for (deck in listOf(clip.first.curves.a, clip.first.curves.b)) {
                for (curve in deck.values) check(curve.zipWithNext().all { (l, r) -> l.bar < r.bar })
            }
        }
    }

    @Test fun unsyncedDeckReachesEndWhenShown() {
        val slower = BlendFixtures.track("b", bpm = 90.0)
        val p = edit(1).plan.copy(bars = 4, tempoA = 120.0, tempoB = 90.0, endAMs = 92000.0, gainDb = 0.0)
        val clip = TransitionClip(p, a, slower)
        val point = clip.points[clip.points.lastIndex - 1]
        assertEquals(8000.0, point.secondMs, 0.001)
        assertEquals(4.0, clip.second.map.bar(point.secondMs), 0.001)
        assertEquals(1.0, clip.second.values(point.secondMs).gain, 0.001)
        for (kind in listOf(BlendKind.ECHO, BlendKind.DROP)) {
            val shifted = p.copy(kind = kind, inAtBar = 1, inMs = 3000.0)
            val map = com.folzy.sonar.core.blend.BlendBarMap.b(shifted, slower)
            assertEquals(1.0, map.bar(3000.0), 0.001)
            assertEquals(4.0, map.bar(9000.0), 0.001)
        }
    }

    @Test fun boundariesAndMissingAnalysis() {
        val e = edit()
        assertNull(ClipEdit.create(e.plan, a.copy(gridStable = false), b))
        assertNull(ClipEdit.create(e.plan, a, b.copy(durationMs = 100.0)))
        assertNull(ClipEdit.create(e.plan, a.copy(bpm = Double.NaN), b))
        assertFails { e.renderPlan(e.original.copy(start = -9.0)) }
        assertFails { e.renderPlan(e.original.copy(swap = 32.0)) }
        assertFails { e.renderPlan(e.original.copy(end = 32.01)) }
        assertFails { e.renderPlan(e.original.copy(end = 41.0)) }
        val exact = e.renderPlan(e.original.copy(start = -1.0 / 64, end = 32 + 1.0 / 64))
        assertEquals(84000 - 500.0 / 64, exact.points[1].firstMs, 0.001)
        assertEquals(100000 + 500.0 / 64, exact.points.last().firstMs, 0.001)
    }

    @Test fun lanesUseOneClockAndOnlyTimedVocals() {
        val e = edit()
        val d = e.original.copy(start = 1.0, end = 31.0, swap = 16.0)
        val lanes = ClipLanes(e.renderPlan(d), d, true)
        assertEquals(15f, lanes.seconds)
        assertEquals(7, lanes.bars.size)
        assertEquals(0.5f, lanes.swap)
        assertEquals(lanes.first.map { it.first }, lanes.second.map { it.first })
        assertNull(lanes.intervals(null, true))
        val vocals = com.folzy.sonar.core.blend.BlendVocalTiming(1.0, listOf(
            com.folzy.sonar.core.blend.BlendVocalTiming.Span(83000.0, 92000.0,
                com.folzy.sonar.core.blend.BlendVocalTiming.Role.MAIN)))
        assertEquals(listOf(0f to 0.5f), lanes.intervals(vocals, true))
        assertEquals(emptyList(), lanes.intervals(vocals, false))
    }

    @Test fun undoAndAutoDoNotOverwriteTheStoredVersion() {
        val root = Files.createTempDirectory("versions").toFile()
        try {
            val e = edit()
            val saved = e.original.copy(start = -1.0)
            val file = ClipStore(root, "b".repeat(64))
            val id = ClipRecipe.edition(e, "first", "second")
            file.write(e, saved, id) { true }
            val d = ClipDraft(e)
            d.apply(saved)
            d.apply(saved.copy(swap = 16.015625))
            d.undo()
            assertEquals(saved, d.marks)
            d.apply(e.original)
            assertEquals(e.original, d.marks)
            d.undo()
            assertEquals(saved, d.marks)
            d.close()
            assertEquals(false, d.canUndo)
            assertEquals(e.original, d.marks)
            assertEquals(saved, ClipStore(root, "b".repeat(64)).restore(e, id))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun leaderSkipWhileReadingEitherFileRevokesBothStartAndSave() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("listener").toFile()
        try {
            val e = edit()
            val files = listOf(e.a, e.b).associate { it.ref to File(root, it.ref).apply { writeBytes(ByteArray(131073)) } }
            val start = PlaybackState(context = "list", accountGeneration = 5, timelineEpoch = 11)
            val request = ClipPermit(start, 5)
            for (target in listOf(e.a.ref, e.b.ref)) {
                var playback = start
                var skip = false
                var starts = 0
                val key = "c".repeat(64)
                fun current() = request.allows(playback, 5, false)
                val pair = ClipBinding.open(e, root, key, { ref ->
                    if (skip && ref == target) playback = start.copy(context = "room:fixture", pos = 1, timelineEpoch = 12)
                    files[ref]
                }, ::current)
                skip = true
                assertFails {
                    pair.verify(::current)
                    starts++
                }
                assertEquals("room:fixture", playback.context)
                assertEquals(1, playback.pos)
                assertEquals(0, starts)
                assertFails { pair.store.write(e, e.original, pair.id, ::current) }
                assertEquals(false, ClipStore(root, key).exists)
                assertEquals(emptySet(), StitchReaders.active())
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun bindingRejectsReplacementAndOwnerChange() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("pair").toFile()
        try {
            val first = File(root, "a").apply { writeText("000") }
            val second = File(root, "b").apply { writeText("001") }
            val files = mapOf("a" to first, "b" to second)
            val snapshot = ClipBinding.open(edit(), root, "a".repeat(64), files::get) { true }
            snapshot.verify { true }
            assertFails { snapshot.verify { false } }
            val stamp = first.lastModified()
            first.writeText("002")
            first.setLastModified(stamp)
            assertFails { snapshot.verify { true } }
            first.writeText("000")
            second.delete()
            assertFails { snapshot.verify { true } }
            assertEquals(emptySet(), StitchReaders.active())
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun persistenceAndOccurrences() {
        val root = Files.createTempDirectory("draft").toFile()
        try {
            val e = edit()
            val file = File(root, "a").apply { writeText("001") }
            fun edition() = ClipRecipe.edition(e, ClipRecipe.fileId(file) { true }, "B")
            val id = edition()
            assertFails { ClipRecipe.fileId(file) { false } }
            fun key(row: String, at: Int = 0, user: String = "one") = ClipRecipe.key("server", user,
                PlaybackState(pos = at, queueOrigins = QueueOrigins(playlists = mapOf(
                    at to PlaylistOrigin("p", row, 1), at + 1 to PlaylistOrigin("p", "b", 1)))), "a", "b")
            val key = key("a")
            assertNotEquals(key, key("a2"))
            assertEquals(key, key("a", 2))
            assertNotEquals(key, key("a", user = "two"))
            val store = ClipStore(root, key)
            val stale = ClipStore(root, key)
            val marks = e.original.copy(start = 1.0)
            assertNull(store.restore(e, id))
            assertFails { store.write(e, marks, id) { false } }
            store.write(e, marks, id) { true }
            assertFails { stale.write(e, null, id) { true } }
            assertEquals(marks, ClipStore(root, key).restore(e, id))
            val stamp = file.lastModified()
            file.writeText("002")
            file.setLastModified(stamp)
            assertNull(ClipStore(root, key).restore(e, edition()))
            store.write(e, e.original, id) { true }
            assertEquals(e.original, store.restore(e, id))
            store.write(e, null, id) { true }
            assertNull(ClipStore(root, key).restore(e, id))
        } finally {
            root.deleteRecursively()
        }
    }
}
