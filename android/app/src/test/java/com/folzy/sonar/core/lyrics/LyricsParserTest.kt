package com.folzy.sonar.core.lyrics

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Разбор LRC, enhanced-LRC и простого текста — те же случаи, что `LyricsSourceTests.swift` и Rust-тесты `lyrics/mod.rs`. */
class LyricsParserTest {
    @Test
    fun explicitVoicesPreserveOrderAndUnknownTags() {
        val rows = LyricsParser.parseLRC("[00:01.00][00:05.00]v1: A\n[00:02.00]v2: B\n[00:03.00]bg: C\n[00:04.00]X: D", 6.0)
        assertEquals(listOf("v1", "v2", null, null, "v1"), rows.map { it.agent })
        assertTrue(rows[2].isBackground)
        assertEquals(listOf("A", "B", "C", "X: D", "A"), rows.map { it.text })
    }

    @Test
    fun simultaneousVoicesShareIntervalAndDelayedWordsRepeatAtSameOffset() {
        val rows = LyricsParser.parseLRC(
            "[offset:+500]\n[00:01][00:11]v1: <00:02>A <00:03>B\n" +
                "[00:01]v2: C\n[00:01]bg: D\n[00:06]E", 15.0,
        )
        assertEquals(listOf("A B", "C", "D", "E", "A B"), rows.map { it.text })
        assertEquals(listOf(5.5, 5.5, 5.5), rows.take(3).map { it.end })
        assertEquals(listOf(1.5, 2.5), rows.first().words.map { it.start })
        assertEquals(listOf(11.5, 12.5), rows.last().words.map { it.start })
        val zero = LyricsParser.parseLRC("[offset:+1500]\n[00:01]<00:01>A <00:04>B", 6.0).single()
        assertEquals(0.0, zero.start)
        assertEquals(listOf(0.0, 2.5), zero.words.map { it.start })
    }

    private val delta = 1e-9

    @Test
    fun `lines get durations and pauses and background`() {
        val lrc = "[ar:x]\n[00:01.00]Раз\n[00:03.50]Два\n[00:05.00]\n[00:06.00]\n[00:08.00](эхо)\n"
        val l = LyricsParser.parseLRC(lrc, 12.0)
        assertEquals(4, l.size)
        assertEquals("Раз", l[0].text)
        assertEquals(2.5, l[0].duration, delta)
        assertTrue(l[2].isPause)
        assertEquals(3.0, l[2].duration, delta)
        assertTrue(l[3].isBackground)
        assertEquals(4.0, l[3].duration, delta) // до конца трека
        assertEquals(listOf(0, 1, 2, 3), l.map { it.id })
    }

    @Test
    fun `several tags in a line and offset shift`() {
        val l = LyricsParser.parseLRC("[offset:+500]\n[00:10.00][00:02.00]Припев\n[00:05.00]Куплет", 0.0)
        assertEquals(listOf(1.5, 4.5, 9.5), l.map { it.start })
        assertEquals(listOf("Припев", "Куплет", "Припев"), l.map { it.text })
        assertEquals(10.0, l[2].duration, delta) // трек неизвестен — 10 с
    }

    @Test
    fun `enhanced words keep timings and spaces`() {
        val l = LyricsParser.parseLRC("[00:01.00]<00:01.00>Hello <00:01.50>world<00:02.40>\n[00:03.00]<00:03.00>Next", 5.0)
        assertEquals("Hello world", l[0].text)
        assertEquals(2, l[0].words.size)
        assertTrue(l[0].words[0].spaceAfter)
        assertFalse(l[0].words[1].spaceAfter)
        assertEquals(0.5, l[0].words[0].duration, delta)
        assertEquals(0.9, l[0].words[1].duration, delta)
        assertEquals(2.0, l[1].words[0].duration, delta)
    }

    @Test
    fun `carriage returns and junk lines are dropped`() {
        val l = LyricsParser.parseLRC("[00:00.50]\r\n[00:01.00]Раз\r\nмусор без тега\r\n[00:02.00]Два [00:03.00] не тег", 0.0)
        // пустая строка в начале убрана; [00:03.00] посреди строки — тег слова, в текст он не попадает
        assertEquals(listOf("Раз", "Два не тег"), l.map { it.text })
    }

    private fun wordTexts(line: LyricLine) = line.words.map { it.text }

    @Test
    fun `square word tags become words`() {
        val lrc = "[00:22.064]Я,[00:22.064] [00:00.000]а[00:23.774]\n" +
            "[00:24.329]BU[00:24.329]SHI,[00:24.631] [00:00.000]а,[00:25.241] [00:00.000]слу[00:25.943]шай,"
        val l = LyricsParser.parseLRC(lrc, 60.0)
        assertEquals(2, l.size)
        assertEquals("Я, а", l[0].text)
        assertEquals("BUSHI, а, слушай,", l[1].text)
        for (line in l) {
            assertFalse(line.text.contains('[') || line.text.contains(']'))
            assertTrue(line.words.zipWithNext().all { (a, b) -> b.start >= a.start }, "время слов по порядку: ${line.words}")
            assertTrue(line.words.none { it.text.contains('[') })
        }
        assertEquals(listOf("Я,", "а"), wordTexts(l[0]))
        assertEquals(listOf("BU", "SHI,", "а,", "слу", "шай,"), wordTexts(l[1]))
        assertEquals(1.71, l[0].words[1].duration, delta) // конец «а» — 00:23.774
        val w = l[1].words
        assertEquals(25.943, w[4].start, delta)
        assertTrue(w[2].spaceAfter)
        assertFalse(w[3].spaceAfter)
        // мусорный 00:00.000 слова не даёт
        assertTrue(l.flatMap { it.words }.all { it.start > 20.0 })
    }

    @Test
    fun `garbage and out of order tags give clean text`() {
        // только мусор — слов нет, текст чистый
        var l = LyricsParser.parseLRC("[00:10.00]Привет [00:00.000]мир", 0.0)
        assertEquals("Привет мир", l[0].text)
        assertTrue(l[0].words.isEmpty())
        // время слов не по порядку — без пословной синхронизации
        l = LyricsParser.parseLRC("[00:30.00]раз[00:31.00] два[00:30.50] три", 0.0)
        assertEquals("раз два три", l[0].text)
        assertTrue(l[0].words.isEmpty())
        // время раньше строки больше чем на секунду — мусор
        l = LyricsParser.parseLRC("[01:00.00]а[00:20.00]б", 0.0)
        assertEquals("аб", l[0].text)
        assertTrue(l[0].words.isEmpty())
        // угловые теги вне порядка
        l = LyricsParser.parseLRC("[00:05.00]<00:06.00>а <00:05.50>б", 0.0)
        assertEquals("а б", l[0].text)
        assertTrue(l[0].words.isEmpty())
    }

    @Test
    fun `timecodes never reach text`() {
        assertEquals("а б, в", LyricsParser.stripTimecodes("а  [00:01.5] б <00:02.00> , в"))
        val p = LyricsParser.plainLines("Строка [00:12.345] раз\n<00:01.00>Два")
        assertEquals(listOf("Строка раз", "Два"), p.map { it.text })
        // кэш со старым разбором
        val old = Lyrics(
            lines = listOf(
                LyricLine(
                    0, 22.0, 23.0, "Я,[00:22.064] [00:00.000]а[00:23.774]",
                    listOf(LyricWord(22.0, 23.0, "Я,[00:22.064]"), LyricWord(23.0, 23.5, "[00:00.000]")),
                ),
            ),
            synced = true,
            wordSynced = true,
            source = Lyrics.LRCLIB,
        )
        val clean = LyricsParser.sanitize(old)
        assertEquals("Я, а", clean.lines[0].text)
        assertEquals(listOf("Я,"), wordTexts(clean.lines[0]))
    }

    @Test
    fun `plain text collapses blank lines`() {
        assertEquals(listOf("Один", "", "Два"), LyricsParser.plainLines("\n\nОдин\n\n\nДва\n\n").map { it.text })
    }

    @Test
    fun `build renumbers lines and detects word sync`() {
        val lines = LyricsParser.parseLRC("[00:01.00]<00:01.00>a<00:02.00>\n[00:03.00]b", 10.0)
        val lyrics = Lyrics.build(lines, synced = true, source = Lyrics.LRCLIB)
        assertTrue(lyrics.wordSynced)
        assertEquals(listOf(0, 1), lyrics.lines.map { it.id })
        assertFalse(Lyrics.build(lines, synced = false, source = Lyrics.GENIUS).wordSynced)
    }
}
