package com.folzy.sonar.core.blend

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Оценки переходов (docs/BLEND.md §8) — порт `ios/SonarTests/BlendRatingsTests.swift` ↔ `ratings.test.ts`;
// менять во всех местах: окно закрывается через минуту, ответ пишется один раз и обновляет баланс, после сбоя записи
// можно ответить снова, новый переход сбрасывает ответ и окно, без вопроса ничего не пишется.

private class ManualTimer(val sec: Double, private val run: () -> Unit) : BlendTimer {
    var cancelled = false
        private set

    override fun cancel() {
        cancelled = true
    }

    fun fire() {
        if (!cancelled) run()
    }
}

class BlendRatingsTest {
    private val timers = ArrayList<ManualTimer>()
    private var writes = 0
    private var writeOk = true
    private val clock = 1_000_000_000_000L

    private fun make(): BlendRatings =
        BlendRatings(
            now = { clock },
            after = { sec, run -> ManualTimer(sec, run).also { timers.add(it) } },
            write = {
                writes += 1
                writeOk
            },
        )

    private val ab = BlendDone("sc:1", "ym:2", BlendKind.BASS)

    @Test
    fun windowClosesAfterMinute() {
        val r = make()
        r.open(ab)
        assertEquals(ab, r.ask)
        assertEquals(BlendRatings.WINDOW_SEC, timers.last().sec, 0.0)
        timers.last().fire()
        assertNull(r.ask)
    }

    @Test
    fun answerWrittenOnceAndBalanceUpdates() {
        val r = make()
        r.open(ab)
        r.rate(-1)
        r.rate(1)
        assertEquals(1, writes)
        assertEquals(-1, r.answer)
        assertEquals(-1.0, r.balance[BlendKind.BASS] ?: 9.0, 0.0)
        r.open(BlendDone("ym:2", "sc:3", BlendKind.BASS))
        r.rate(1)
        assertEquals(0.0, r.balance[BlendKind.BASS] ?: 9.0, 1e-9)
    }

    @Test
    fun ratedAnswerIsReportedOnceAndFailedWriteIsNot() {
        val r = make()
        val got = ArrayList<Pair<BlendDone, Int>>()
        r.onRated = { done, score -> got.add(done to score) }
        r.open(ab)
        writeOk = false
        r.rate(1)
        assertTrue(got.isEmpty(), "не записалось — сводке не сообщаем")
        writeOk = true
        r.rate(-1)
        r.rate(1)
        assertEquals(listOf(ab to -1), got, "оценка — один раз, для суточной сводки")
    }

    @Test
    fun failedWriteLetsAnswerAgain() {
        val r = make()
        r.open(ab)
        writeOk = false
        r.rate(1)
        assertNull(r.answer)
        assertNull(r.balance[BlendKind.BASS])
        writeOk = true
        r.rate(1)
        assertEquals(1, r.answer)
        assertEquals(1.0, r.balance[BlendKind.BASS] ?: 9.0, 0.0)
    }

    @Test
    fun newTransitionResetsAnswerAndWindow() {
        val r = make()
        r.open(ab)
        r.rate(1)
        val first = timers.last()
        val next = BlendDone("ym:2", "sc:3", BlendKind.ECHO)
        r.open(next)
        assertTrue(first.cancelled)
        assertNull(r.answer)
        assertEquals(next, r.ask)
        first.fire()
        assertEquals(next, r.ask)
    }

    @Test
    fun nothingWrittenWithoutQuestion() {
        val r = make()
        r.rate(1)
        assertEquals(0, writes)
        assertNull(r.answer)
    }

    @Test
    fun balanceIgnoresOldEntries() {
        val day = 86_400_000L
        val now = 100 * day
        val entries = listOf(
            BlendRatingEntry("a", "b", BlendKind.DROP, -1, now - 61 * day),
            BlendRatingEntry("a", "b", BlendKind.DROP, 1, now - day),
            BlendRatingEntry("a", "b", BlendKind.SMOOTH, -1, now),
        )
        val b = BlendRatingMath.balance(entries, now - BlendRatings.DAYS * day)
        assertEquals(mapOf(BlendKind.DROP to 1.0, BlendKind.SMOOTH to -1.0), b)
    }

    @Test
    fun clearWipesBalanceAndWritesEmptyList() {
        val r = make()
        r.open(ab)
        r.rate(1)
        r.clear()
        assertTrue(r.balance.isEmpty())
        assertEquals(2, writes)
    }
}
