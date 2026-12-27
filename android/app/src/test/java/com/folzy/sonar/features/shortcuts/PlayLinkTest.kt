package com.folzy.sonar.features.shortcuts

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class PlayLinkTest {
    @Test
    fun `round trip - каждая цель разбирается из собственной ссылки`() {
        for (target in PlayTarget.entries) {
            assertEquals(target, PlayTarget.fromLink("sonar", "play", "/${target.id}"))
        }
    }

    @Test
    fun `uri цели совпадает с тем, что объявлено в ярлыках и на кнопках виджета`() {
        assertEquals("sonar://play/liked", PlayTarget.Liked.uri)
        assertEquals("sonar://play/wave", PlayTarget.Wave.uri)
        assertEquals("sonar://play/capsule", PlayTarget.Capsule.uri)
    }

    @Test
    fun `регистр и хвостовой слэш не важны`() {
        assertEquals(PlayTarget.Wave, PlayTarget.fromLink("SONAR", "Play", "/WAVE/"))
    }

    @Test
    fun `чужие ссылки не разбираются`() {
        assertNull(PlayTarget.fromLink("https", "play", "/liked"))
        assertNull(PlayTarget.fromLink("sonar", "auth", "/liked"))
        assertNull(PlayTarget.fromLink("sonar", "play", "/quick"))
        assertNull(PlayTarget.fromLink("sonar", "play", ""))
        assertNull(PlayTarget.fromLink("sonar", "play", null))
        assertNull(PlayTarget.fromLink(null, null, null))
    }

    @Test
    fun `ярлыки приложения - те же три цели, id уникальны, ссылки разбираются`() {
        val specs = AppShortcuts.specs
        assertEquals(setOf(PlayTarget.Wave, PlayTarget.Liked, PlayTarget.Capsule), specs.map { it.target }.toSet())
        assertEquals(specs.size, specs.map { it.id }.toSet().size)
        for (spec in specs) {
            val (scheme, rest) = spec.target.uri.split("://")
            val (host, path) = rest.split("/", limit = 2)
            assertEquals(spec.target, PlayTarget.fromLink(scheme, host, "/$path"))
        }
    }

    @Test
    fun `ссылка ждёт, пока открыт поток первого запуска или ворота входа`() {
        assertFalse(PlayLinkGate.canPlay(flowOpen = true, gateRequired = false))
        assertFalse(PlayLinkGate.canPlay(flowOpen = false, gateRequired = true))
        assertFalse(PlayLinkGate.canPlay(flowOpen = true, gateRequired = true))
        assertTrue(PlayLinkGate.canPlay(flowOpen = false, gateRequired = false))
    }

    @Test
    fun `inbox отдаёт цель один раз и не стирает более свежую`() {
        PlayLinkInbox.offer(PlayTarget.Liked)
        val first = requireNotNull(PlayLinkInbox.pending.value)
        assertEquals(PlayTarget.Liked, first.target)
        assertTrue(first.accepts("current"))
        PlayLinkInbox.offer(PlayTarget.Wave, "before")
        assertFalse(PlayLinkInbox.take(first))
        val old = requireNotNull(PlayLinkInbox.pending.value)
        assertEquals(PlayTarget.Wave, old.target)
        assertFalse(old.accepts("after"))
        PlayLinkInbox.offer(PlayTarget.Wave, "after")
        assertFalse(PlayLinkInbox.take(old))
        val fresh = requireNotNull(PlayLinkInbox.pending.value)
        assertTrue(fresh.accepts("after"))
        assertTrue(PlayLinkInbox.take(fresh))
        assertFalse(PlayLinkInbox.take(fresh))
        assertNull(PlayLinkInbox.pending.value)
    }
}

class QuickPlayLogicTest {
    private fun track(n: Int) = Track(ref = "sc:$n", title = "t$n", artist = "a")
    private val tracks = (1..5).map(::track)

    private fun wave(mix: WaveMix) = QuickPlayLogic.plan(PlayTarget.Wave, emptyList(), emptyList(), false, mix) { 0 }

    @Test
    fun `Sonar Mix не идёт - запуск, на паузе - продолжить, играет - ничего (как QuickPlay на iPhone)`() {
        assertEquals(QuickPlayPlan.WaveStart, wave(WaveMix.Off))
        assertEquals(QuickPlayPlan.WaveResume, wave(WaveMix.Paused))
        assertEquals(QuickPlayPlan.WaveKeep, wave(WaveMix.Playing))
    }

    @Test
    fun `состояние Mix - только волна по лайкам с текущим треком, иначе Off`() {
        assertEquals(WaveMix.Off, WaveMix.of(ownWave = false, hasCurrent = true, isPlaying = true))
        assertEquals(WaveMix.Off, WaveMix.of(ownWave = true, hasCurrent = false, isPlaying = false))
        assertEquals(WaveMix.Paused, WaveMix.of(ownWave = true, hasCurrent = true, isPlaying = false))
        assertEquals(WaveMix.Playing, WaveMix.of(ownWave = true, hasCurrent = true, isPlaying = true))
    }

    @Test
    fun `Любимые идут с начала, а при перемешивании - со случайного`() {
        val straight = QuickPlayLogic.plan(PlayTarget.Liked, tracks, emptyList(), shuffle = false) { 3 }
        assertEquals(QuickPlayPlan.Queue(tracks, 0, "Любимые"), straight)
        val shuffled = QuickPlayLogic.plan(PlayTarget.Liked, tracks, emptyList(), shuffle = true) { 3 }
        assertEquals(QuickPlayPlan.Queue(tracks, 3, "Любимые"), shuffled)
    }

    @Test
    fun `случайный индекс не выходит за список, из одного трека - всегда нуль`() {
        assertEquals(4, QuickPlayLogic.startIndex(5, shuffle = true) { 99 })
        assertEquals(0, QuickPlayLogic.startIndex(5, shuffle = true) { -7 })
        assertEquals(0, QuickPlayLogic.startIndex(1, shuffle = true) { 0 })
    }

    @Test
    fun `капсула берёт свой список и свою подпись`() {
        val plan = QuickPlayLogic.plan(PlayTarget.Capsule, emptyList(), tracks, shuffle = false) { 0 }
        assertEquals(QuickPlayPlan.Queue(tracks, 0, "Капсула дня"), plan)
    }

    @Test
    fun `пустой список - сообщение вместо запуска`() {
        val plan = QuickPlayLogic.plan(PlayTarget.Liked, emptyList(), emptyList(), shuffle = true) { 0 }
        assertTrue(plan is QuickPlayPlan.Empty)
    }
}
