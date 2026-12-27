package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import com.folzy.sonar.core.blend.SetBuilder
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.blend.SetEnergy
import com.folzy.sonar.core.blend.BlendPhrase
import com.folzy.sonar.core.blend.PhraseKind
import com.folzy.sonar.core.model.Track
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// Сет-билдер (docs/PACK_2.md §1) — порт `BlendSetStore.swift`: прогресс анализа «7 из 23», порядок после всех ответов,
// закрытие отменяет ждущих и глушит поздние ответы, «Играть» и ⊕ «В мои плейлисты». На диск сет ничего не пишет (как на
// iPhone), поэтому проверяется логика, а не JSON.

/** Хаб руками: ответы выдаёт тест. */
class FakeAccess : BlendAnalysisAccess {
    val answers = LinkedHashMap<String, (BlendAnalysis?) -> Unit>()
    val ready = HashMap<String, BlendAnalysis>()
    val failed = HashSet<String>()
    val cancelled = ArrayList<String>()
    val partyCalls = ArrayList<List<String>>()

    override fun peek(ref: String) = ready[ref]

    override fun state(ref: String) = when {
        ref in ready -> BlendAnalysisState.READY
        ref in failed -> BlendAnalysisState.FAILED
        else -> BlendAnalysisState.NONE
    }

    override fun requestLow(ref: String, done: (BlendAnalysis?) -> Unit) {
        answers[ref] = done
    }

    override fun party(refs: List<String>) {
        partyCalls.add(refs)
    }

    override fun cancel(refs: List<String>) {
        cancelled.addAll(refs)
    }

    fun answer(ref: String, bpm: Double? = 124.0, key: Int? = 0) {
        val analysis = bpm?.let { BlendFixtures.an(ref, -10.0, it).copy(key = key) }
        answers.getValue(ref)(analysis)
    }
}

class BlendSetStoreTest {
    private fun tracks(n: Int) = (0 until n).map { Track(ref = "sc:$it", title = "t$it", artist = "a") }

    private class Player : BlendSetPlayer {
        var played: Triple<List<Track>, Int, String>? = null
        override fun play(list: List<Track>, at: Int, context: String) {
            played = Triple(list, at, context)
        }
    }

    @Test
    fun staleDismissCannotCloseAnotherSessionWithTheSameTracks() {
        val store = BlendSetStore(FakeAccess()) {}
        store.start(tracks(2), "Список")
        val first = requireNotNull(store.state.value.session)
        store.start(tracks(2), "Список")
        val second = requireNotNull(store.state.value.session)
        assertTrue(first != second)
        store.close(first)
        assertEquals(second, store.state.value.session)
        assertEquals(2, store.state.value.total)
        store.close(second)
        assertNull(store.state.value.session)
        assertTrue(store.state.value.tracks.isEmpty())
    }

    @Test
    fun startAsksEveryTrackOnceAndCountsProgress() {
        val access = FakeAccess()
        var blend = 0
        val store = BlendSetStore(access) { blend += 1 }

        store.start(tracks(3) + tracks(1), "Лето")

        assertEquals(listOf("sc:0", "sc:1", "sc:2"), access.answers.keys.toList(), "повтор отброшен")
        assertEquals(3, store.state.value.total)
        assertTrue(store.state.value.analyzing)
        assertNull(store.result())

        access.answer("sc:0")
        access.answer("sc:1", bpm = null)
        assertEquals(2, store.state.value.done)
        assertTrue(store.state.value.analyzing)
        assertNull(store.result())
        assertNull(store.state.value.found["sc:1"], "не вышло — null, но трек посчитан")
        assertEquals(0, blend)
    }

    @Test
    fun resultAppearsAfterAllAnswersAndIsCachedPerState() {
        val access = FakeAccess()
        val store = BlendSetStore(access) {}
        store.start(tracks(3), "Лето")
        for (ref in access.answers.keys.toList()) access.answer(ref)

        val result = store.result()

        assertNotNull(result)
        assertEquals(3, result.rows.size)
        assertSame(result, store.result(), "шторка читает несколько раз за кадр")
        assertEquals(3, store.rows(result).size)
        store.setCurve(SetCurve.FLAT)
        assertEquals(SetCurve.FLAT, store.state.value.curve)
        assertNotNull(store.result())
    }

    @Test
    fun unanalyzedTracksStillGetRows() {
        val access = FakeAccess()
        val store = BlendSetStore(access) {}
        store.start(tracks(2), "Лето")
        access.answer("sc:0", bpm = null)
        access.answer("sc:1")

        val rows = store.rows(store.result()!!)

        assertEquals(2, rows.size)
        assertEquals(setOf(true, false), rows.map { it.row.analyzed }.toSet())
    }

    @Test
    fun hugeListIsCutToLimit() {
        val access = FakeAccess()
        val store = BlendSetStore(access) {}

        store.start(tracks(SetBuilder.MAX_TRACKS + 25), "Любимые")

        assertEquals(SetBuilder.MAX_TRACKS, store.state.value.total)
        assertEquals(25, store.state.value.cut)
        assertEquals(SetBuilder.MAX_TRACKS, access.answers.size)
    }

    @Test
    fun emptyListChangesNothing() {
        val access = FakeAccess()
        val store = BlendSetStore(access) {}
        store.start(tracks(2), "Лето")
        store.start(emptyList(), "Пусто")
        assertEquals("Лето", store.state.value.name)
    }

    @Test
    fun closeCancelsWaitingAndIgnoresLateAnswers() {
        val access = FakeAccess()
        val store = BlendSetStore(access) {}
        store.start(tracks(2), "Лето")
        val late = access.answers.getValue("sc:0")

        store.close()
        late(BlendFixtures.an("sc:0", -10.0))

        assertEquals(listOf("sc:0", "sc:1"), access.cancelled)
        assertEquals(0, store.state.value.total)
        assertEquals(0, store.state.value.done)
        assertTrue(store.state.value.found.isEmpty())
    }

    @Test
    fun restartDropsAnswersOfOldSetAndKeepsCurve() {
        val access = FakeAccess()
        val store = BlendSetStore(access) {}
        store.start(tracks(2), "Старый")
        store.setCurve(SetCurve.WAVE)
        store.setCurve(SetCurve.FLAT)
        val old = access.answers.getValue("sc:0")

        store.start(listOf(Track(ref = "ym:9", title = "n", artist = "a")), "Новый")
        old(BlendFixtures.an("sc:0", -10.0))

        assertEquals("Новый", store.state.value.name)
        assertEquals(SetCurve.FLAT, store.state.value.curve)
        assertEquals(0, store.state.value.done)
        assertEquals("ym:9", store.track("ym:9")?.ref)
        assertNull(store.track("sc:0"))
    }

    @Test
    fun playEnablesBlendQueuesInSetOrderAndCloses() {
        val access = FakeAccess()
        var blend = 0
        val store = BlendSetStore(access) { blend += 1 }
        val player = Player()
        store.start(tracks(3), "Лето")

        store.play(player)
        assertNull(player.played, "пока считается — не играем")

        for (ref in access.answers.keys.toList()) access.answer(ref)
        store.play(player)

        val (list, at, context) = player.played!!
        assertEquals(3, list.size)
        assertEquals(0, at)
        assertEquals("Сет · Лето", context)
        assertEquals(1, blend)
        assertEquals(0, store.state.value.total, "сборщик закрылся")
    }

    @Test
    fun playIsRefusedWhenDeepLockIsClosed() {
        val access = FakeAccess()
        var blend = 0
        var refused = 0
        val store = BlendSetStore(access, deepRefused = { refused += 1; true }) { blend += 1 }
        val player = Player()
        store.start(tracks(3), "Лето")
        for (ref in access.answers.keys.toList()) access.answer(ref)

        store.play(player)

        // без подписки: `audio.blend` не пишем, очередь не запускаем, сет остаётся открытым
        assertEquals(1, refused)
        assertEquals(0, blend)
        assertNull(player.played)
        assertEquals(3, store.state.value.total)

        // замок открыт (подписка появилась) — тот же сет играет
        val open = BlendSetStore(access, deepRefused = { false }) { blend += 1 }
        open.start(tracks(3), "Лето")
        for (ref in access.answers.keys.toList()) access.answer(ref)
        open.play(player)
        assertEquals(1, blend)
        assertEquals(3, player.played!!.first.size)
    }

    @Test
    fun takeGivesNamedSetAndCloses() {
        val access = FakeAccess()
        val store = BlendSetStore(access) {}
        assertNull(store.take())
        store.start(tracks(2), "Лето")
        for (ref in access.answers.keys.toList()) access.answer(ref)

        val take = store.take()

        assertEquals("Сет · Лето", take?.name)
        assertEquals(2, take?.tracks?.size)
        assertFalse(store.state.value.analyzing)
        assertEquals(0, store.state.value.total)
    }

    @Test fun previewDoesNotPlayOrWriteAndBothActionsUseOnlyTheShownRows() = runBlocking {
        for (save in listOf(true, false)) {
            val access = FakeAccess()
            var writes = 0
            val store = BlendSetStore(access) { writes++ }
            val player = Player()
            val list = tracks(20).map { it.copy(durationMs = 180_000) }
            store.start(list, "Север")
            store.setMinutes(20)
            access.answers.keys.toList().forEach { access.answer(it, bpm = null) }
            assertNull(store.result())
            store.play(player)
            assertNull(store.take())
            store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
            val preview = requireNotNull(store.result())
            assertEquals(list.take(6), store.rows(preview).map { it.track })
            assertEquals(1_050_000.0, store.state.value.timed?.durationMs)
            assertNull(player.played)
            assertEquals(0, writes)
            assertEquals(list, store.state.value.tracks)
            if (save) {
                assertEquals(list.take(6), store.take()?.tracks)
                assertEquals(0, writes)
            } else {
                store.play(player)
                assertEquals(list.take(6), player.played?.first)
                assertEquals(1, writes)
            }
            assertEquals(0, store.state.value.minutes)
        }
    }

    @Test fun staleCalculationCannotReplaceANewCurveOrTheWholeList() = runBlocking {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("preview changed settings") }
        store.start(tracks(3), "Север")
        access.answers.keys.toList().forEach { access.answer(it) }
        store.setMinutes(20)
        val stale = store.state.value
        try {
            store.forecast(stale, BlendSettings.defaults, 6.0, false) { _, _ ->
                store.setMinutes(45)
                store.setMinutes(20)
                null
            }
        } catch (_: CancellationException) {
            // Прежний запрос снят со счёта при смене длительности.
        }
        assertNull(store.result())
        store.forecast(stale, BlendSettings.defaults, 6.0, false) { _, _ -> error("old request") }
        assertNull(store.state.value.timed)
        store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
        assertEquals(3, store.result()?.rows?.size)
        store.setCurve(SetCurve.RISE)
        assertNull(store.state.value.timed)
        store.setMinutes(0)
        assertEquals(3, store.result()?.rows?.size)
        assertTrue(access.cancelled.isEmpty())
    }

    @Test fun noKnownLengthMeansNoQueueAndNoEmptyPlaylist() = runBlocking {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("preview changed settings") }
        store.start(tracks(2), "Север")
        access.answers.keys.toList().forEach { access.answer(it, bpm = null) }
        store.setMinutes(45)
        store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
        assertEquals(2, store.state.value.timed?.unknown)
        assertNull(store.result())
        assertNull(store.take())
        val player = Player()
        store.play(player)
        assertNull(player.played)
        assertEquals(2, store.state.value.total)
    }

    @Test fun oneAnalysisPerRefButPinsAndActionsUseIndividualOccurrences() {
        for (save in listOf(false, true)) {
            val access = FakeAccess()
            var writes = 0
            val store = BlendSetStore(access) { writes++ }
            val player = Player()
            val list = tracks(12) + tracks(1).single().copy(title = "Вторая запись")
            store.start(list, "Север")
            access.answer("sc:0")
            access.answer("sc:0")
            assertEquals(1, store.state.value.done)
            access.answers.keys.drop(1).forEach { access.answer(it) }
            val pins = setOf(0, 4, 8, 12)
            for (slot in pins) store.toggle(slot)
            store.toggle(14)
            assertEquals(pins, store.state.value.pins)
            assertTrue(store.canRebuild())
            store.rebuild()
            store.setCurve(SetCurve.RISE)
            val preview = requireNotNull(store.result())
            val items = store.rows(preview)
            assertEquals(listOf(0, 2, 3, 1, 4, 6, 7, 5, 8, 10, 11, 9, 12), items.map { it.row.slot })
            assertEquals(list.last(), items.last().track)
            assertEquals(list, store.state.value.tracks)
            assertEquals(12, access.answers.size)
            assertTrue(access.cancelled.isEmpty())
            assertNull(player.played)
            assertEquals(0, writes)
            if (save) {
                assertEquals(items.map { it.track }, store.take()?.tracks)
                assertEquals(0, writes)
            } else {
                store.play(player)
                assertEquals(items.map { it.track }, player.played?.first)
                assertEquals(1, writes)
            }
            assertTrue(store.state.value.pins.isEmpty())
        }
    }

    @Test fun shorteningThatWouldOmitAPinRestoresTheLastConfirmedPreview() = runBlocking {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("preview changed settings") }
        store.start(tracks(13).map { it.copy(durationMs = 180_000) }, "Север")
        access.answers.keys.toList().forEach { access.answer(it, bpm = null) }
        store.toggle(11)
        assertFalse(store.canRebuild())
        val before = store.result()
        store.setMinutes(20)
        val stale = store.state.value
        store.setCurve(SetCurve.FLAT)
        store.forecast(stale, BlendSettings.defaults, 6.0, false) { _, _ -> null }
        assertNull(store.result())
        store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
        assertEquals(0, store.state.value.minutes)
        assertEquals(SetCurve.WAVE, store.state.value.curve)
        assertTrue(store.state.value.pinsDoNotFit)
        assertEquals(before, store.result())
        assertEquals(setOf(11), store.state.value.pins)
        store.toggle(11)
        assertFalse(store.state.value.pinsDoNotFit)
        store.setMinutes(20)
        store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
        assertEquals(6, store.result()?.rows?.size)
        assertTrue(store.state.value.pins.isEmpty())
    }

    @Test fun changedEffectOrFadeRebuildsTimedSetBeforeStartingAndKeepsItsPins() = runBlocking {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("playback must wait") }
        store.start(tracks(8).map { it.copy(durationMs = 180_000) }, "Проба")
        access.answers.keys.toList().forEach { access.answer(it, bpm = null) }
        store.setMinutes(20)
        store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
        val original = requireNotNull(store.state.value.timed)
        val inputs = requireNotNull(original.inputs)
        store.toggle(requireNotNull(original.result.rows.first().slot))
        val pinned = store.state.value
        assertTrue(store.confirmTiming(pinned, inputs))
        assertFalse(store.confirmTiming(pinned, inputs.copy(crossfadeSec = 10.0)))
        assertNull(store.result())
        assertEquals(original, store.state.value.pending)
        store.forecast(store.state.value, BlendSettings.defaults, 10.0, false) { _, _ -> null }
        val second = store.state.value
        assertEquals(pinned.pins, second.pins)
        assertEquals(10.0, second.timed?.inputs?.crossfadeSec)
        assertFalse(store.confirmTiming(pinned, inputs))
        assertSame(second, store.state.value)
        assertFalse(store.confirmTiming(second, inputs.copy(crossfadeSec = 10.0, linked = true)))
        assertNull(store.result())
        store.forecast(store.state.value, BlendSettings.defaults, 10.0, true) { _, _ -> null }
        val third = store.state.value
        val settings = BlendSettings.defaults.copy(lengthSec = 16.0)
        assertFalse(store.confirmTiming(third, requireNotNull(third.timed?.inputs).copy(settings = settings)))
        assertNull(store.result())
    }

    @Test fun timedRebuildKeepsHiddenTailAfterTheVisibleOrderAndPinsSurviveASecondCalculation() = runBlocking {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("preview changed settings") }
        store.start(tracks(13), "Север")
        access.answers.keys.toList().forEach { access.answer(it) }
        store.setMinutes(20)
        suspend fun preview() {
            store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> null }
        }
        preview()
        val before = requireNotNull(store.result()).rows
        assertTrue(before.size in 5..10)
        store.toggle(0)
        store.toggle(4)
        store.rebuild()
        assertEquals(before, store.state.value.pending?.result?.rows)
        assertNull(store.result(), "Во время пересборки старые строки нельзя запустить")
        assertFalse(store.save { error("stale copy") })
        store.toggle(5)
        assertEquals(setOf(0, 4), store.state.value.pins)
        preview()
        val after = requireNotNull(store.result()).rows
        assertNull(store.state.value.pending)
        assertEquals(listOf(0, 2, 3, 1, 4), after.take(5).map { it.slot })
        store.setMinutes(45)
        preview()
        val longer = requireNotNull(store.result()).rows
        assertEquals(after, longer.take(after.size))
        assertEquals(13, longer.size)
        store.setMinutes(20)
        preview()
        assertEquals(after, store.result()?.rows)
        store.setMinutes(45)
        store.forecast(store.state.value, BlendSettings.defaults, 6.0, false) { _, _ -> error("failed") }
        assertEquals(20, store.state.value.minutes)
        assertEquals(after, store.result()?.rows)
        assertTrue(store.state.value.timeFailed)
        store.close()
        assertTrue(store.state.value.pins.isEmpty())
        assertTrue(access.partyCalls.isEmpty())
    }

    @Test fun actionsCheckCurrentOccurrencesWithoutChangingShuffleOrTheDraft() {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("validation changed settings") }
        val list = tracks(3) + tracks(1).single().copy(title = "Повтор")
        store.start(list, "Север")
        access.answers.keys.toList().forEach { access.answer(it) }
        val result = requireNotNull(store.result())
        assertNull(store.state.value.issue(result, list, shuffle = true, offline = false) { false })
        store.toggle(3)
        val state = store.state.value
        assertEquals(SetIssue.ORDER, state.issue(result, list.dropLast(1), false, offline = false) { true })
        assertEquals(SetIssue.ORDER, state.issue(result, list.reversed(), false, offline = false) { true })
        assertEquals(SetIssue.ORDER, state.issue(result, list.dropLast(1) + list.first(), false, offline = false) { true })
        assertEquals(SetIssue.SHUFFLE, state.issue(result, list, true, offline = false) { true })
        assertEquals(SetIssue.UNAVAILABLE, state.issue(result, list, false, offline = false) { it != "sc:1" })
        val removed = list.map { it.copy(available = it.ref != "sc:2") }
        assertEquals(SetIssue.UNAVAILABLE, state.issue(result, removed, false, offline = false) { true })
        assertNull(state.issue(result, list, false, offline = false) { true })
        assertSame(state, store.state.value)
        assertSame(result, store.result())
    }

    @Test fun refusedCopyKeepsPinsAndSuccessfulCopyCannotDismissANewerSet() {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("saving changed settings") }
        store.start(tracks(4), "Лето")
        access.answers.keys.toList().forEach { access.answer(it) }
        store.toggle(2)
        val state = store.state.value
        assertFalse(store.save { false })
        assertSame(state, store.state.value)
        assertEquals(setOf(2), state.pins)
        assertTrue(store.save {
            assertEquals(tracks(4), it.tracks)
            store.start(tracks(3), "Осень")
            true
        })
        assertEquals("Осень", store.state.value.name)
        assertTrue(store.state.value.pins.isEmpty())
    }

    @Test fun ownerBoundaryAlsoInvalidatesAReopenedAccountWithTheSameTracks() {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("stale action") }
        store.start(tracks(4), "Сет", ownerGeneration = 1)
        val old = requireNotNull(store.state.value.session)
        access.answers.keys.toList().forEach { access.answer(it) }
        store.toggle(2)
        store.ownerChanged(old, ownerGeneration = 1)
        assertEquals(setOf(2), store.state.value.pins)
        store.ownerChanged(old, ownerGeneration = 3)
        assertNull(store.result())
        assertNull(store.take())
        store.play(Player())
        store.start(tracks(4), "Сет", ownerGeneration = 3)
        store.ownerChanged(old, ownerGeneration = 4)
        assertNotNull(store.state.value.session)
        assertEquals(3L, store.state.value.ownerGeneration)
        assertTrue(store.state.value.pins.isEmpty())
    }

    private val levels = listOf(65, 10, 80, 35, 50, 25, 90, 0, 60, 15, 95, 40, 55, 20, 100, 5, 70, 30)

    private fun energyStore(
        size: Int = levels.size, loudness: (Int) -> Double = { -18.0 + 12.0 * levels[it] / 100 },
        bars: (Int) -> Int = { 90 },
    ): BlendSetStore {
        val access = FakeAccess()
        val store = BlendSetStore(access) { error("draft changed playback") }
        val selected = tracks(size).mapIndexed { i, track -> track.copy(durationMs = bars(i) * 2000) }
        store.start(selected, "Сет", ownerGeneration = 4)
        for ((i, track) in selected.withIndex()) {
            val count = bars(i)
            val a = BlendFixtures.track(track.ref, 120.0, nBars = count, tailMs = 0.0, loudness = loudness(i))
            access.answers.getValue(track.ref)(a.copy(
                version = 2, bars = a.bars.copy(kicks = List(count) { 0x1111 }),
                phrases = listOf(PhraseKind.INTRO, PhraseKind.BODY, PhraseKind.BUILD, PhraseKind.DROP,
                    PhraseKind.BODY, PhraseKind.OUTRO).mapIndexed { n, kind -> BlendPhrase(n * 16, kind) }.filter { it.bar < count },
            ))
        }
        return store
    }

    private suspend fun BlendSetStore.calculate(linked: Boolean = false): TimedSet {
        forecast(state.value, BlendSettings.defaults, 6.0, linked) { _, _ -> null }
        return requireNotNull(state.value.timed)
    }

    @Test fun changingLengthDoesNotRebasePinsOnThePreviousManualResult() = runBlocking {
        val store = energyStore(13, loudness = { it - 18.0 })
        val source = (0..12).toList()
        store.setCurve(SetCurve.RISE)
        store.toggle(0)
        store.setEnergy(SetEnergy.preset(SetCurve.FALL))
        assertTrue(store.result()!!.rows.map { it.slot } != source)
        assertEquals(source, store.state.value.order)
        store.setMinutes(20)
        store.setEnergy(SetEnergy.preset(SetCurve.WAVE))
        assertEquals(0, store.calculate().result.rows.first().slot)
        assertEquals(source, store.state.value.order)
        store.setMinutes(0)
        store.setMinutes(20)
        assertEquals(0, store.calculate().result.rows.first().slot)
        assertEquals(source, store.state.value.order)
    }

    @Test fun alternatingShortAndLongTracksLeaveTheActualRemainder() = runBlocking {
        val store = energyStore { if (it % 2 == 0) 30 else 180 }
        store.setMinutes(20)
        val first = store.calculate()
        store.setEnergy(SetEnergy.preset(SetCurve.FALL))
        val changed = store.calculate()
        for (answer in listOf(first, changed)) {
            val slots = answer.result.rows.map { requireNotNull(it.slot) }
            assertEquals(slots.size, slots.distinct().size)
            assertEquals(slots.sumOf { if (it % 2 == 0) 60_000.0 else 360_000.0 }, answer.dryMs)
            assertTrue(answer.durationMs in 1.0..1_200_000.0)
            assertEquals(1_200_000.0 - answer.durationMs, answer.remainingMs)
        }
        store.setCurve(SetCurve.WAVE)
        assertSame(first, store.calculate())
    }

    @Test fun manualGoalsUseTheActualG01HorizonBeforeAndAfterPinning() = runBlocking {
        val store = energyStore()
        store.setEnergy(SetEnergy(0, 100, 0))
        store.setMinutes(20)
        val first = store.calculate().result.rows
        val slot = requireNotNull(first.first().slot)
        store.toggle(slot)
        for ((minutes, count) in listOf(20 to 7, 45 to 16, 20 to 7)) {
            store.setMinutes(minutes)
            val rows = store.calculate().result.rows
            val actual = rows.map { levels[requireNotNull(it.slot)] }
            assertEquals(count, rows.size)
            assertEquals(slot, rows.first().slot)
            // Те же уровни, что в android/qa/studio_set.py --energy, включая дробные дБ.
            assertEquals(
                if (minutes == 20) listOf(0, 35, 65, 100, 70, 40, 5)
                else listOf(0, 15, 25, 40, 55, 65, 80, 100, 95, 90, 70, 60, 50, 35, 30, 5),
                actual,
            )
            assertEquals(setOf(slot), store.state.value.pins)
        }
        store.setEnergy(SetEnergy(100, 0, 100))
        val inverted = store.calculate().result.rows
        assertEquals(slot, inverted.first().slot)
        assertTrue(levels[requireNotNull(inverted.last().slot)] >= 90)
    }

    @Test fun baselineIsReusedOnlyWhenItStillMatchesAndPresetClearsTheEdit() = runBlocking {
        val store = energyStore()
        store.setMinutes(20)
        val base = store.calculate()
        store.setEnergy(SetEnergy(100, 0, 100))
        val custom = store.calculate()
        assertEquals(100, levels[requireNotNull(custom.result.rows.first().slot)])
        assertEquals(0, levels[requireNotNull(custom.result.rows[3].slot)])
        store.setCurve(SetCurve.WAVE)
        assertNull(store.state.value.energy)
        assertSame(base, store.calculate())
        store.setEnergy(SetEnergy(10, 90, 30))
        store.calculate(linked = true)
        store.setCurve(SetCurve.WAVE)
        assertTrue(base !== store.calculate(linked = true))
    }

    @Test fun listMayEndBeforeTheTargetAndAnOldOwnerCannotPublishTheDraft() = runBlocking {
        val store = energyStore(4)
        store.setMinutes(90)
        store.setEnergy(SetEnergy(100, 0, 100))
        val answer = store.calculate()
        assertEquals(4, answer.result.rows.size)
        assertTrue(answer.remainingMs > 0)
        assertEquals(80, levels[requireNotNull(answer.result.rows.first().slot)])
        store.setMinutes(0)
        assertEquals(4, store.result()?.rows?.size)
        store.setMinutes(20)
        val stale = store.state.value
        store.ownerChanged(requireNotNull(stale.session), ownerGeneration = 5)
        store.forecast(stale, BlendSettings.defaults, 6.0, false) { _, _ -> error("stale") }
        assertFalse(store.save { error("stale copy") })
        assertNull(store.state.value.energy)
    }
}
