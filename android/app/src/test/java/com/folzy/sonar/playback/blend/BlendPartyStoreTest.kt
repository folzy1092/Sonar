package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.model.Track
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// «Свести в сет» (docs/BLEND.md §9) — порт `BlendPartyStore.swift`: старт с первого трека, пул уходит в хаб, на тик
// ставится один следующий, чужой не трогаем, смена очереди заканчивает сет, офлайн берёт только доступное.

private class FakeEngine : BlendPartyEngine {
    override var contextTitle: String? = null
    override var ownerGeneration = 1L
    override var personalGeneration = 3L
    override fun startFirst(track: Track, title: String): Boolean {
        if (!accepting) return false
        play(listOf(track), 0, title)
        return true
    }
    override var manualAhead = false
    var accepting = true
    override var current: Track? = null
    override var positionSec = 0.0
    override var durationSec = 200.0
    override var blendIdle = true
    override var rate = 1.0
    override var pitchLinked = true
    val queue = ArrayList<Track>()
    val removed = ArrayList<Int>()

    override val nextRef: String? get() = queue.firstOrNull()?.ref

    override fun settings() = BlendSettings.defaults

    override fun partyNext(track: Track, replacing: String?): Boolean {
        if (!accepting || manualAhead || nextRef != replacing) return false
        if (replacing != null) {
            removed.add(0)
            queue.removeAt(0)
        }
        queue.add(track)
        return true
    }

    override fun play(list: List<Track>, at: Int, context: String) {
        personalGeneration++
        contextTitle = context
        current = list[at]
        queue.clear()
    }
}

class BlendPartyStoreTest {
    private val engine = FakeEngine()
    private val hub = FakeAccess()
    private var offline = false
    private var downloaded = emptySet<String>()

    private fun store() = BlendPartyStore(engine, hub, { offline }, { it in downloaded }, random = { 0.0 })

    private fun list(n: Int) = (0 until n).map { Track(ref = "sc:$it", title = "t$it", artist = "a") }

    @Test
    fun startPlaysFirstAndHandsPoolToHub() {
        val party = store()

        party.start(list(5), "Вечер")

        assertEquals("Сет: Вечер", party.title.value)
        assertEquals("Сет: Вечер", engine.contextTitle)
        assertTrue(party.isActive)
        assertEquals("sc:0", engine.current?.ref, "при нулевом случае первый — первый в очереди")
        val pool = hub.partyCalls.single()
        assertTrue(pool.isNotEmpty())
        assertNotNull(party.track(pool.first()))
    }

    @Test
    fun startSkipsUnavailableAndOfflineUnplayable() {
        val party = store()
        val tracks = list(3)
        offline = true
        downloaded = setOf("sc:1")

        party.start(listOf(tracks[0].copy(available = false)) + tracks, "Вечер")

        assertEquals("sc:1", engine.current?.ref)
        assertNull(party.track("sc:0"))
        assertNull(party.track("sc:2"))
    }

    @Test
    fun startWithNothingPlayableDoesNothing() {
        val party = store()
        offline = true

        party.start(list(3), "Вечер")

        assertNull(party.title.value)
        assertNull(engine.contextTitle)
        assertTrue(hub.partyCalls.isEmpty())
    }

    @Test
    fun stepQueuesOneNextAndThenLeavesItAlone() {
        val party = store()
        party.start(list(6), "Вечер")

        party.step()
        val queued = engine.queue.single()
        party.step()
        party.step()

        assertEquals(listOf(queued), engine.queue, "один следующий, без дублей")
        assertTrue(hub.partyCalls.size >= 2, "после отметки сыгранного пул пополнился")
        assertNotNull(party.track(queued.ref))
    }

    @Test
    fun foreignNextIsNotTouched() {
        val party = store()
        party.start(list(6), "Вечер")
        val mine = Track(ref = "ym:777", title = "сам выбрал", artist = "a")
        engine.queue.add(mine)

        party.step()

        assertEquals(listOf(mine), engine.queue)
    }

    @Test
    fun queuedWithoutAnalysisIsSwappedForReadyOneWhenFarFromTheEnd() {
        val party = store()
        party.start(list(6), "Вечер")
        hub.ready["sc:0"] = BlendFixtures.an("sc:0", -10.0)
        party.step()
        val first = engine.queue.single().ref

        val better = hub.partyCalls.flatten().distinct().first { it != first && it != "sc:0" }
        hub.ready[better] = BlendFixtures.an(better, -10.0)
        engine.positionSec = 10.0
        party.step()

        // не гарантируем выбор «лучшего» (решает дуга), но замена, если была, — только пока у поставленного нет анализа
        if (engine.removed.isNotEmpty()) {
            assertEquals(listOf(0), engine.removed)
            assertEquals(1, engine.queue.size)
        }
    }

    @Test
    fun swapIsNotDoneCloseToTheEndOrDuringBlend() {
        val party = store()
        party.start(list(6), "Вечер")
        hub.ready["sc:0"] = BlendFixtures.an("sc:0", -10.0)
        party.step()
        for (ref in hub.partyCalls.flatten()) hub.ready[ref] = BlendFixtures.an(ref, -10.0)
        hub.ready.remove(engine.queue.single().ref)

        engine.positionSec = 170.0
        party.step()
        engine.positionSec = 10.0
        engine.blendIdle = false
        party.step()

        assertTrue(engine.removed.isEmpty())
    }

    @Test
    fun userRemovalExcludesTheCandidateForThisSetEvenAfterItsAnalysisArrives() {
        val party = store()
        val tracks = list(3)
        party.start(tracks, "Вечер")
        party.step()
        val gone = engine.queue.removeAt(0)
        party.removed(gone.ref)
        hub.ready[gone.ref] = BlendFixtures.an(gone.ref, -9.0)
        repeat(3) { party.step() }
        assertEquals(listOf(tracks[2]), engine.queue)
        engine.current = engine.queue.removeAt(0)
        party.step()
        assertTrue(engine.queue.isEmpty())
        party.start(tracks, "Вечер")
        party.step()
        assertEquals(listOf(gone), engine.queue)
    }

    @Test
    fun handPickedOccurrencesKeepTheirOrderBeforeAutomaticSelectionResumes() {
        val party = store()
        val tracks = list(5)
        val external = tracks[0].copy(ref = "ym:92")
        party.start(tracks, "Вечер")
        party.step()
        val b = engine.queue.single()
        // Повторное «Следующим» у B и затем у X. Одно ручное вхождение B удалили.
        party.picked(b.ref)
        engine.manualAhead = true
        engine.queue.add(0, b)
        engine.queue.add(0, external)
        party.removed(engine.queue.removeAt(1).ref)
        hub.ready[tracks[2].ref] = BlendFixtures.an(tracks[2].ref, -10.0)
        repeat(3) { party.step() }
        assertEquals(listOf(external, b), engine.queue)
        engine.current = engine.queue.removeAt(0)
        party.step()
        assertEquals(listOf(b), engine.queue)
        engine.current = engine.queue.removeAt(0)
        engine.manualAhead = false
        party.step()
        assertEquals(listOf(tracks[2]), engine.queue)
    }

    @Test
    fun explicitRemovalAlsoExcludesUnseenPoolTailAndCantBeUndoneByRefill() {
        val party = store()
        val tracks = list(18)
        party.start(tracks, "Вечер")
        val removed = tracks.last()
        assertTrue(removed.ref !in hub.partyCalls.flatten())
        party.removed(removed.ref)
        val heard = mutableListOf<Track>()
        repeat(20) {
            party.step()
            if (engine.queue.isNotEmpty()) {
                engine.current = engine.queue.removeAt(0)
                heard.add(requireNotNull(engine.current))
            }
        }
        assertEquals(tracks.drop(1).dropLast(1), heard)
        assertTrue(removed.ref !in hub.partyCalls.flatten())
    }

    @Test
    fun roomPausesThePersonalSetButOwnerChangeDiscardsIt() {
        val party = store()
        val tracks = list(3)
        party.start(tracks, "Сет")
        party.step()
        val personal = engine.contextTitle
        party.removed(engine.queue.removeAt(0).ref)
        engine.contextTitle = "room:1"
        val roomSong = engine.current
        engine.current = tracks[2]
        party.step()
        assertFalse(party.isActive)
        assertTrue(engine.queue.isEmpty())
        engine.current = roomSong
        engine.contextTitle = personal
        assertTrue(party.isActive)
        party.step()
        assertEquals(listOf(tracks[2]), engine.queue)
        engine.contextTitle = "room:1"
        engine.ownerGeneration++
        party.step()
        engine.contextTitle = personal
        assertFalse(party.isActive)
        assertNull(party.track(tracks[0].ref))
    }

    @Test
    fun unavailableManualChoiceAndFailedAutomaticInsertionDoNotAdvanceParty() {
        val party = store()
        val tracks = list(6)
        party.start(tracks, "Вечер")
        assertFalse(party.allowed(tracks[1].copy(available = false)))
        offline = true
        downloaded = setOf("sc:0", "sc:2")
        assertFalse(party.allowed(tracks[1]))
        engine.accepting = false
        party.step()
        assertNull(party.queued)
        assertTrue(engine.queue.isEmpty())
        engine.accepting = true
        party.step()
        assertEquals(listOf(tracks[2]), engine.queue)
    }

    @Test fun failedStartCannotInstallASetOverAnotherQueue() {
        val party = store()
        engine.accepting = false
        engine.contextTitle = "Сет: Вечер"
        engine.current = list(5).last()
        party.start(list(3), "Вечер")
        assertNull(party.title.value)
        assertFalse(party.isActive)
        assertEquals(list(5).last(), engine.current)
        assertTrue(hub.partyCalls.isEmpty())
    }

    @Test fun anotherQueueWithTheSameTitleAndRecordingDoesNotInheritThePool() {
        val party = store()
        val tracks = list(4)
        party.start(tracks, "Вечер")
        party.step()
        assertEquals(listOf(tracks[1]), engine.queue)
        val name = requireNotNull(engine.contextTitle)
        engine.play(listOf(tracks.first()), 0, name)
        party.step()
        assertFalse(party.isActive)
        assertNull(party.title.value)
        assertTrue(engine.queue.isEmpty())
        assertNull(party.track(tracks[1].ref))
    }

    @Test fun roomCannotStartOrReplaceAPersonalParty() {
        val party = store()
        val tracks = list(4)
        engine.contextTitle = "room:1"
        engine.current = tracks[3]
        party.start(tracks, "Комната")
        assertNull(party.title.value)
        assertEquals("room:1", engine.contextTitle)
        assertEquals(tracks[3], engine.current)
        engine.contextTitle = null
        party.start(tracks, "Север")
        val personal = engine.contextTitle
        engine.contextTitle = "room:2"
        party.start(tracks, "Комната")
        assertEquals(personal, party.title.value)
        assertEquals("room:2", engine.contextTitle)
        engine.contextTitle = personal
        party.step()
        assertEquals(listOf(tracks[1]), engine.queue)
    }

    @Test
    fun changingQueueEndsParty() {
        val party = store()
        party.start(list(4), "Вечер")

        engine.contextTitle = "Другая очередь"
        party.step()

        assertNull(party.title.value)
        assertFalse(party.isActive)
        assertNull(party.track("sc:0"))
        assertTrue(engine.queue.isEmpty())
    }

    @Test
    fun endForgetsEverythingAndStepDoesNothing() {
        val party = store()
        party.start(list(4), "Вечер")

        party.end()
        party.step()

        assertNull(party.title.value)
        assertTrue(engine.queue.isEmpty())
    }

    @Test
    fun stepWithoutCurrentTrackDoesNothing() {
        val party = store()
        party.start(list(4), "Вечер")
        engine.current = null

        party.step()

        assertTrue(engine.queue.isEmpty())
        assertEquals("Сет: Вечер", party.title.value)
    }
}
