package com.folzy.sonar.core.blend

import com.folzy.sonar.core.model.ServiceID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.Test

// Формат журнала переходов (docs/BLEND_DIAG.md) — порт `testTraceFormatting` / `testRenderWatch…` из
// `ios/SonarTests/BlendControllerTests.swift` и `trace.test.ts`; менять во всех местах.

class BlendTraceTest {
    @Test
    fun deckSnapshotLineFormat() {
        val deck = BlendDeckSnapshot(
            title = "Song", artist = "Artist", ref = "sc:123", bpm = 128.0, pos = 61.2, dur = 184.0, rate = 1.067,
            vol = 0.84, state = "playing", playing = true,
        )
        assertEquals(
            "\"Song\" — Artist [SoundCloud sc:123] bpm=128.0 pos=61.20/184.00 rate=1.067 vol=0.84 state=playing",
            BlendTrace.describe(deck),
        )
        // нет данных — так и пишем
        val bare = BlendTrace.describe(BlendDeckSnapshot(ref = "ym:7", state = "paused"))
        assertTrue("title=нет" in bare && "bpm=нет" in bare && "pos=нет" in bare && "rate=нет" in bare, bare)
        assertTrue("[Yandex Music ym:7]" in bare, bare)
        assertEquals("state=none", BlendTrace.describe(BlendDeckSnapshot()))
        assertEquals("state=released", BlendTrace.describe(BlendDeckSnapshot(state = "released")))
        val via = BlendTrace.describe(deck.copy(via = ServiceID.Yt))
        assertTrue("[SoundCloud sc:123 via YouTube Music]" in via, via)
        assertEquals("Файл local:x", BlendTrace.source("local:x"))
        assertEquals("weird", BlendTrace.source("weird"))
        // разделитель строки в названии не ломает разбор
        val piped = BlendTrace.describe(deck.copy(title = "a|b\nc"))
        assertTrue("\"a/b c\"" in piped, piped)
    }

    @Test
    fun opIsSplitFromExtra() {
        assertEquals(113 to "deck=B ms=113", BlendTrace.splitOp("op=113 deck=B ms=113"))
        assertEquals(0 to "", BlendTrace.splitOp("op=0"))
        assertEquals(0 to "deck=A", BlendTrace.splitOp("deck=A"))
    }

    @Test
    fun eventLineAndIds() {
        assertEquals(
            "BLEND PROMOTE_COMPLETED id=t1-00ab +5200 op=3 active=A→B decks=1 | A: state=released | B: state=playing | x=1",
            BlendTrace.line("PROMOTE_COMPLETED", "t1-00ab", 5200, 3, "A", "B", 1, "state=released", "state=playing", "x=1"),
        )
        val a = BlendTrace.newId()
        val b = BlendTrace.newId()
        assertNotEquals(a, b)
        assertTrue(Regex("t\\d+-[0-9a-f]{4}").matches(a), a)
    }

    @Test
    fun limiterCutsOnlyNoisyLinesAndCountsDropped() {
        val l = BlendLogLimiter(perSec = 10, budget = BlendLogBudget())
        var allowed = 0
        repeat(30) { if (l.allow(1.0 + it * 0.01, noisy = true)) allowed += 1 }
        assertEquals(10, allowed)
        assertEquals(20, l.takeDropped())
        assertEquals(0, l.takeDropped())
        // важные события идут всегда, даже когда окно забито
        assertTrue(l.allow(1.2, noisy = false))
        // новое окно — шумные снова проходят
        assertTrue(l.allow(2.5, noisy = true))
    }

    /** Важные строки не съедают бюджет окна: после пачки важных шумные всё равно проходят все 10. */
    @Test
    fun importantLinesDoNotEatNoisyWindowBudget() {
        val l = BlendLogLimiter(perSec = 10, budget = BlendLogBudget())
        repeat(50) { assertTrue(l.allow(1.0 + it * 0.001, noisy = false)) }
        var allowed = 0
        repeat(15) { if (l.allow(1.06 + it * 0.001, noisy = true)) allowed += 1 }
        assertEquals(10, allowed)
        assertEquals(5, l.takeDropped())
    }

    /** Бюджет байт на сессию: исчерпан — шумные не пишем (и считаем выброшенными), важные идут. */
    @Test
    fun byteBudgetStopsNoisyLinesButNotImportantOnes() {
        val budget = BlendLogBudget(maxBytes = 1_000)
        val l = BlendLogLimiter(perSec = 100, budget = budget)
        assertTrue(l.allow(1.0, noisy = true))
        l.charge(600)
        assertTrue(l.allow(1.1, noisy = true))
        l.charge(500)
        assertTrue(budget.exhausted)
        assertFalse(l.allow(1.2, noisy = true))
        assertFalse(l.allow(1.3, noisy = true))
        assertEquals(2, l.takeDropped())
        assertTrue(l.allow(1.4, noisy = false))
        // другое окно, другой лимитер, тот же бюджет процесса
        assertFalse(BlendLogLimiter(budget = budget).allow(50.0, noisy = true))
    }

    @Test
    fun lineSizeCountsUtf8BytesAndOverhead() {
        assertEquals(3 + BlendLogBudget.LINE_OVERHEAD, BlendLogBudget.sizeOf("abc"))
        assertEquals(6 + BlendLogBudget.LINE_OVERHEAD, BlendLogBudget.sizeOf("абв"))
        assertEquals(240 * 1024, BlendLogBudget.DEFAULT_BYTES)
    }

    /** Сброс цепочки посреди игры — да; после перемотки, на паузе и первый отчёт нового дека — нет. */
    @Test
    fun renderWatchCountsOnlyResetsInTheMiddleOfPlay() {
        val w = BlendRenderWatch()
        // первый отчёт — точка отсчёта
        assertEquals(0, w.resetsMidPlay(2, playing = true, now = 10.0))
        // играет давно, счётчик вырос — это запись скорости на играющем деке
        assertEquals(1, w.resetsMidPlay(3, playing = true, now = 11.0))
        assertEquals(0, w.resetsMidPlay(3, playing = true, now = 11.1))
        // перемотка (наша или пользователя): сброс ожидаем
        w.noteSeek(12.0)
        assertEquals(0, w.resetsMidPlay(4, playing = true, now = 12.1))
        // дек только что заиграл после паузы
        assertEquals(0, w.resetsMidPlay(4, playing = false, now = 13.0))
        assertEquals(0, w.resetsMidPlay(5, playing = true, now = 13.05))
        // и снова посреди игры
        assertEquals(2, w.resetsMidPlay(7, playing = true, now = 14.0))
        assertFalse(w.resetsMidPlay(7, playing = true, now = 15.0) > 0)
    }

    /** Счётчик сбросов у звукового тракта: слив потока и новая настройка. */
    @Test
    fun dspCoreCountsFlushAndPrepare() {
        val core = com.folzy.sonar.playback.blend.BlendDspCore()
        assertEquals(0, core.resets)
        core.prepare(44_100.0, 2)
        core.flush()
        core.flush()
        assertEquals(3, core.resets)
    }
}
