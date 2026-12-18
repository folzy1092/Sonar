package com.folzy.sonar.core.blend

import java.util.Locale
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// Карточка «Следующий переход» (docs/BLEND.md §10.1) — порт `ios/SonarTests/BlendViewTests.swift`
// ↔ `view.test.ts`: какое состояние показать и числа плана; менять во всех местах.

class BlendViewTest {
    private val aMinor = 21
    private val eMinor = 16

    private val anA = BlendFixtures.track("a", key = aMinor)
    private val anB = BlendFixtures.track("b", key = eMinor)
    private val plans by lazy {
        BlendPlanner.plan(anA, anB, BlendFixtures.opts { it.copy(type = BlendType.BASS, cutSec = 16.0, tempoTolPct = 8.0) })
    }

    private fun input(edit: (BlendView.CardInput) -> BlendView.CardInput = { it }): BlendView.CardInput =
        edit(
            BlendView.CardInput(
                on = true, repeatOne = false, a = "a", b = "b",
                stateA = BlendAnalysisState.READY, stateB = BlendAnalysisState.READY, failed = false,
                next = BlendNext("a", "b", plans[0], 1, plans.size),
                anA = anA, anB = anB, rateA = 1.0,
            ),
        )

    private fun planCard(c: BlendView.CardInput): BlendView.PlanCard? = (BlendView.card(c) as? BlendView.Card.Plan)?.card

    @Test
    fun planCardNumbers() {
        assertFalse(plans.isEmpty())
        val c = assertNotNull(planCard(input()))
        assertEquals(plans[0].kind, c.kind)
        assertTrue(c.sync)
        // 128 BPM: такт 1.875 с
        assertEquals(plans[0].bars.toDouble() * 1.875, c.sec, 0.05)
        assertEquals(listOf(1, plans.size), listOf(c.rank, c.total))
        assertEquals(listOf(128, 128), listOf(c.tempoA, c.tempoB))
        assertEquals(listOf("8A", "9A"), listOf(c.keyA, c.keyB))
        assertEquals(listOf(plans[0].outMs, plans[0].inMs), listOf(c.outMs, c.inMs))
    }

    @Test
    fun preparedDurationAndOverlapAreNotInferredFromBarCount() {
        val c = assertNotNull(planCard(input { it.copy(next = it.next?.copy(durationMs = 12500.0, overlapMs = 6250.0)) }))
        assertEquals(12.5, c.sec)
        assertEquals(6250.0, c.overlapMs)
        assertEquals(plans[0].endAMs, c.endAMs)
    }

    @Test
    fun ownRateShortensSeconds() {
        val fast = assertNotNull(planCard(input { it.copy(rateA = 2.0) }))
        val normal = assertNotNull(planCard(input()))
        assertEquals(normal.sec / 2, fast.sec, 0.05)
    }

    @Test
    fun unknownKeyIsAbsent() {
        val c = assertNotNull(planCard(input { it.copy(anB = BlendFixtures.track("b", key = null)) }))
        assertEquals(null, c.keyB)
    }

    @Test
    fun stateOrder() {
        assertEquals(BlendView.Card.Off, BlendView.card(input { it.copy(on = false) }))
        assertEquals(BlendView.Card.Idle, BlendView.card(input { it.copy(a = null, repeatOne = true) }))
        assertEquals(BlendView.Card.RepeatOne, BlendView.card(input { it.copy(repeatOne = true, b = null) }))
        assertEquals(BlendView.Card.Last, BlendView.card(input { it.copy(b = null, failed = true) }))
        assertEquals(BlendView.Card.NoPlan, BlendView.card(input { it.copy(failed = true, stateB = BlendAnalysisState.FAILED) }))
        assertEquals(BlendView.Card.NoAnalysis, BlendView.card(input { it.copy(stateB = BlendAnalysisState.FAILED) }))
    }

    @Test
    fun countingThenWaiting() {
        assertEquals(
            BlendView.Card.Counting,
            BlendView.card(input { it.copy(stateB = BlendAnalysisState.PENDING, next = null, anB = null) }),
        )
        assertEquals(BlendView.Card.Counting, BlendView.card(input { it.copy(stateA = BlendAnalysisState.NONE, next = null) }))
        assertEquals(BlendView.Card.Waiting, BlendView.card(input { it.copy(next = null) }))
    }

    @Test
    fun stalePlanHidden() {
        val stale = input { it.copy(next = BlendNext("a", "c", plans[0], 1, 8)) }
        assertEquals(BlendView.Card.Waiting, BlendView.card(stale))
    }

    @Test
    fun buttonLabel() {
        assertEquals("Авто", BlendView.buttonLabel(true, BlendType.AUTO))
        assertEquals("Бас", BlendView.buttonLabel(true, BlendType.BASS))
        assertEquals("", BlendView.buttonLabel(false, BlendType.BASS))
    }

    @Test
    fun lengthNames() {
        assertEquals(listOf("Коротко", "Норм", "Длинно"), BlendPrefs.lengths.map { BlendView.lengthText(it) })
    }

    @Test
    fun analysisLine() {
        val a = BlendFixtures.track("a", key = aMinor).copy(loudness = -9.84)
        fun two(x: Double) = String.format(Locale.US, "%.2f", x)
        assertEquals("128.0 BPM · ${two(a.bpmConf)} · 8A · ${two(a.keyConf)} · −9.8 LUFS", BlendView.analysisLine(a))
        assertTrue(BlendView.analysisLine(a.copy(key = null)).contains(" · — · "))
    }

    @Test
    fun minusSign() {
        assertEquals("−9.8", BlendView.minus(-9.84, 1))
        assertEquals("0.0", BlendView.minus(-0.01, 1))
        assertEquals("3", BlendView.minus(3.0))
    }

    @Test
    fun phaseText() {
        assertEquals("Отладка::идёт", BlendView.phaseText(BlendPhase.RUNNING))
        assertEquals("Отладка::кроссфейд", BlendView.phaseText(BlendPhase.FALLBACK))
    }

    @Test
    fun stateTextCoversEveryCardWithoutPlan() {
        assertEquals(null, BlendView.Card.Off.stateText)
        assertEquals("Подбираю момент…", BlendView.Card.Waiting.stateText)
        assertEquals("Не удалось прочитать звук трека", BlendView.failureText("decode"))
        assertEquals("Не удалось скачать трек для анализа", BlendView.failureText("что угодно"))
    }
}
