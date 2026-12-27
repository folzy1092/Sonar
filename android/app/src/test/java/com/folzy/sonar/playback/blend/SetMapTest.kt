package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PrivateListening
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SetMapTest {
    @get:Rule val tmp = TemporaryFolder()
    private val privacy = PrivateListening()
    private val map = SetMap(privacy)
    private val source = SetList("playlist", "p", itemIds = listOf("A", "A2", "B"))
    private val origins = setQueueOrigins(source, listOf(1, 2, 0), null, privacy.mark())
    private val slots = origins.setRows
    private val tracks = listOf("sc:11", "sc:22", "sc:11").map { Track(it, it, "Studio", url = "not-stored") }
    private val a = BlendFixtures.an("sc:11", -12.0, 128.0)
    private val b = BlendFixtures.track("sc:22")
    private val plan = BlendFixtures.planOf(BlendKind.BASS)
    private val curves = com.folzy.sonar.core.blend.BlendMix.curvesFor(plan, 24000.0)
    private val done = BlendDone(a.ref, b.ref, plan.kind)

    @Test fun onlyAcceptedOccurrencesFromThisSetEnterMap() {
        fun accept(pos: Int = 0) = map.accept(slots, tracks, pos, 1, done, plan, a, b, curves)
        accept()
        map.ended(slots[1])
        assertEquals(null, map.finished.value)
        assertTrue(map.pairs.value.isEmpty())
        map.begin(slots.getValue(0))
        map.accept(slots, tracks, 0, 2, done, plan, a, b, curves)
        map.accept(slots, tracks, 0, 1, done.copy(kind = BlendKind.ECHO), plan, a, b, curves)
        map.accept(slots, tracks, 2, 2, done, plan, a, b, curves)
        assertTrue(map.pairs.value.isEmpty())
        accept()
        accept()
        accept(2)
        assertEquals(listOf("A2", "A"), map.pairs.value.map { it.from.itemId })
        map.ended(slots[1])
        assertEquals(slots[1]?.session, map.finished.value)
        map.dismiss()
        assertEquals(null, map.finished.value)
        val changed = origins.remap { if (it == 0) null else it - 1 }
        assertEquals(2, changed.setRows[1]?.position)
        assertEquals("A", changed.playlists[1]?.itemId)
        map.begin(slots.getValue(0).copy(session = "another"))
        accept()
        assertTrue(map.pairs.value.isEmpty())
    }

    @Test fun privateAndReplacedRowsKeepSeparateRules() {
        val replacement = setQueueOrigins(source, listOf(1, 2), 1, privacy.mark())
        assertEquals(null, replacement.setRows[0]?.itemId)
        assertEquals(setOf(1), replacement.playlists.keys)
        assertTrue(setQueueOrigins(source, listOf(0), null, null).setRows.isEmpty())
        assertTrue(setQueueOrigins(source, listOf(0), null, 0L, personal = false).playlists.isEmpty())
        map.begin(slots.getValue(0))
        privacy.set(true)
        privacy.set(false)
        map.accept(slots, tracks, 0, 1, done, plan, a, b, curves)
        assertFalse(map.visible())
        assertTrue(map.pairs.value.isEmpty())
    }

    @Test fun savedPlanRendersOriginalClockAfterRestartAndNeverIncludesUrls() {
        map.begin(slots.getValue(0))
        map.accept(slots, tracks, 0, 1, done, plan, a, b, curves)
        val pair = map.pairs.value.single()
        val dir = tmp.newFolder()
        val files = SetPairFiles(dir, "server", "user")
        var active = true
        assertFails { files.toggle(pair, true) { active.also { active = false } } }
        assertTrue(files.list().isEmpty())
        files.toggle(pair, true) { true }
        val copy = SetPairFiles(dir, "server", "user").list().single()
        assertEquals(pair, copy)
        // В карте v3 пустая полоса соответствует пустой сетке. Отсутствие полосы означает обрыв.
        assertEquals(emptyList<Double>(), copy.from.analysis.bars.highAttack)
        assertTrue(copy.from.analysis.validFor(a.ref))
        val corrupt = copy.from.analysis.copy(bars = copy.from.analysis.bars.copy(highAttack = null))
        assertFalse(corrupt.validFor(a.ref))
        assertFalse(dir.walk().single { it.extension == "pair" }.readText().contains("not-stored"))
        assertEquals(TransitionClip(plan, a, b, curves).points, TransitionClip(copy.plan, copy.from.analysis, copy.to.analysis, copy.curves).points)
        assertTrue(SetPairFiles(dir, "server", null).list().isEmpty())
        assertTrue(SetPairFiles(dir, "other", "user").list().isEmpty())
        assertTrue(SetPairFiles(dir, "server", "new").list().isEmpty())
        assertFails { files.toggle(pair, false) { false } }
        files.toggle(pair, false) { true }
        assertTrue(files.list().isEmpty())
    }
}
