package com.folzy.sonar.core.lyrics

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Часы текста: текущая строка, прогресс, паузы, сдвиг, плавные часы (порт `core.test.ts` и `LyricsCoreTests.swift`). */
class LyricsClockTest {
    private val eps = 1e-9

    private fun line(start: Double, duration: Double = 1.0, text: String? = null, id: Int = 0) =
        LyricLine(id, start, start + duration, text ?: start.toString(), emptyList())

    // строка под названием в плеере

    @Test
    fun `peek line is current or next`() {
        val lines = listOf(line(5.0, 2.0, "первая"), line(7.0, 3.0, "", 1), line(10.0, 2.0, "вторая", 2))
        assertEquals("первая", LyricsClock.peekLine(lines, 1.0))
        assertEquals("первая", LyricsClock.peekLine(lines, 6.0))
        assertEquals("вторая", LyricsClock.peekLine(lines, 8.0))
        assertNull(LyricsClock.peekLine(lines, 30.0))
    }

    // часы

    @Test
    fun `clock runs smoothly between rare updates`() {
        val c = LyricsPlaybackClock()
        c.play(10.0, 0.0)
        assertEquals(10.25, c.read(0.25), eps)
        c.sample(10.5, 0.5)
        assertEquals(10.75, c.read(0.75), eps)
    }

    @Test
    fun `clock soft and hard sync`() {
        val c = LyricsPlaybackClock()
        c.play(0.0, 0.0)
        c.sample(1.2, 1.0) // часы 1.0, звук 1.2
        assertEquals(1.05, c.now(1.0), eps)
        val h = LyricsPlaybackClock()
        h.play(0.0, 0.0)
        h.sample(5.0, 1.0)
        assertEquals(5.0, h.now(1.0), eps)
    }

    @Test
    fun `clock pause and play`() {
        val c = LyricsPlaybackClock()
        c.play(3.0, 0.0)
        c.hold(3.4)
        assertEquals(3.4, c.read(10.0), eps)
        c.play(3.4, 10.0)
        assertEquals(4.4, c.read(11.0), eps)
    }

    @Test
    fun `clock is monotonic but seek back is allowed`() {
        val c = LyricsPlaybackClock()
        c.play(10.0, 0.0)
        assertEquals(11.0, c.read(1.0), eps)
        c.sample(10.9, 1.0) // звук чуть позади — назад не прыгаем
        assertTrue(c.read(1.0) >= 11.0)
        c.seek(2.0)
        assertEquals(2.0, c.read(1.0), eps)
    }

    @Test
    fun `clock seek forward rates and bounds`() {
        val c = LyricsPlaybackClock()
        c.play(1.0, 0.0)
        c.seek(60.0)
        c.play(60.0, 0.1)
        assertEquals(60.5, c.read(0.6), eps)

        val r = LyricsPlaybackClock()
        r.play(0.0, 0.0, rate = 0.5)
        assertEquals(0.5, r.read(1.0), eps)
        r.setRate(2.0, 0.5, 1.0)
        assertEquals(2.5, r.read(2.0), eps)

        val b = LyricsPlaybackClock()
        b.duration = 3.0
        b.play(2.9, 0.0)
        assertEquals(3.0, b.read(5.0), eps)
        b.seek(-1.0)
        assertEquals(0.0, b.read(0.0), eps)
    }

    // текущая строка

    @Test
    fun `active line searches near previous then binary`() {
        val lines = listOf(line(1.0), line(3.0), line(5.0), line(8.0))
        assertNull(LyricsClock.activeLine(lines, 0.5))
        assertEquals(3, LyricsClock.activeLine(lines, 100.0, 3))
        assertEquals(1, LyricsClock.activeLine(lines, 3.2, 0))
        assertEquals(3, LyricsClock.activeLine(lines, 8.1, 0))
        assertEquals(0, LyricsClock.activeLine(lines, 1.5, 3))
        assertEquals(2, LyricsClock.activeLine(lines, 5.0))
        assertNull(LyricsClock.activeLine(emptyList(), 5.0))
    }

    // прогресс

    @Test
    fun `progress clamps and uses 50 ms for zero duration`() {
        assertEquals(0.0, LyricsClock.progress(1.0, 2.0, 0.5), eps)
        assertEquals(0.5, LyricsClock.progress(1.0, 2.0, 2.0), eps)
        assertEquals(1.0, LyricsClock.progress(1.0, 2.0, 3.0), eps)
        assertEquals(0.5, LyricsClock.progress(1.0, 0.0, 1.025), eps)
        assertEquals(1.0, LyricsClock.progress(1.0, 0.0, 1.06), eps)
        assertEquals(1.0, LyricsClock.pulse(0.5), eps)
    }

    @Test
    fun `word progress real and synthesized`() {
        val words = listOf(LyricWord(1.0, 1.5, "Hello"), LyricWord(1.5, 2.4, "world", spaceAfter = false))
        val real = LyricLine(0, 1.0, 3.0, "Hello world", words)
        val p = LyricsClock.wordProgress(real, 1.95)
        assertEquals(1.0, p[0], eps)
        assertEquals(0.5, p[1], eps)

        val plain = LyricLine(0, 10.0, 14.0, "раз два три", emptyList())
        val synth = LyricsClock.wordProgress(plain, 12.0)
        assertEquals(3, synth.size)
        assertEquals(1.0, synth[0], eps)
        assertEquals(0.5, synth[1], eps)
        assertEquals(0.0, synth[2], eps)
        assertTrue(LyricsClock.wordProgress(LyricLine(0, 1.0, 2.0, "", emptyList()), 1.5).isEmpty())
        assertEquals(0.25, LyricsClock.lineProgress(plain, 11.0), eps)
    }

    @Test
    fun `synth words split by length`() {
        val w = LyricsClock.synthWords(LyricLine(0, 10.0, 14.0, "раз два три", emptyList()))
        assertEquals(listOf("раз", "два", "три"), w.map { it.text })
        assertEquals(10.0, w[0].start, eps)
        assertEquals(14.0, w[2].end, eps)
        assertFalse(w[2].spaceAfter)
        assertTrue(w[0].spaceAfter)
        val long = LyricsClock.synthWords(LyricLine(0, 0.0, 0.0, "a b", emptyList()))
        assertEquals(2.5, long.last().end, eps)
    }

    // паузы «• • •»

    @Test
    fun `gaps intro and instrumental`() {
        val lines = listOf(line(5.0, 2.0, "раз"), line(7.0, 4.0, "", 1), line(11.0, 2.0, "два", 2))
        assertTrue(LyricsClock.isGap(lines, 1.0)) // вступление 5 с
        assertEquals(0.5, LyricsClock.gapProgress(lines, 2.5), eps)
        assertFalse(LyricsClock.isGap(lines, 6.0))
        assertEquals(0.0, LyricsClock.gapProgress(lines, 6.0), eps)
        assertTrue(LyricsClock.isGap(lines, 8.0)) // проигрыш — пустая строка
        assertEquals(0.5, LyricsClock.gapProgress(lines, 9.0), eps)
        assertFalse(LyricsClock.isGap(lines, 12.0))
        assertFalse(LyricsClock.isGap(listOf(line(1.5, 2.0, "раз")), 1.0)) // вступление короче 2 с — без точек
        assertFalse(LyricsClock.isGap(emptyList(), 1.0))
        assertTrue(LyricsClock.hasIntro(lines))
    }

    // сдвиг

    @Test
    fun `offset clamps rounds and formats`() {
        assertEquals(15.0, LyricsClock.clampOffset(20.0), eps)
        assertEquals(-15.0, LyricsClock.clampOffset(-16.0), eps)
        assertEquals(0.123, LyricsClock.clampOffset(0.12345), eps)
        assertEquals(-250, LyricsClock.offsetToMs(-0.25))
        assertEquals(0.0, LyricsClock.offsetFromMs(null), eps)
        assertEquals("+0.250", LyricsClock.formatOffset(0.25))
        assertEquals("−1.000", LyricsClock.formatOffset(-1.0))
        assertEquals("0.000", LyricsClock.formatOffset(0.0))
        assertEquals(0.0, LyricsClock.clampOffset(Double.NaN), eps)
    }

    @Test
    fun `scrolls smoothly only for near jumps`() {
        assertFalse(LyricsClock.scrollsSmoothly(null, 24)) // открыли на середине трека
        assertTrue(LyricsClock.scrollsSmoothly(null, 0))
        assertTrue(LyricsClock.scrollsSmoothly(7, 8))
        assertTrue(LyricsClock.scrollsSmoothly(7, 7 + LyricsClock.SMOOTH_LINES))
        assertFalse(LyricsClock.scrollsSmoothly(30, 5))
        assertFalse(LyricsClock.scrollsSmoothly(5, 30))
    }
}
