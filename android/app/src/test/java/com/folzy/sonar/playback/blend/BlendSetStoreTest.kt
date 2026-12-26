package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import com.folzy.sonar.core.blend.SetBuilder
import com.folzy.sonar.core.blend.SetCurve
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
}
