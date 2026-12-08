package com.folzy.sonar.core.lyrics

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Разбор LRC, enhanced-LRC и простого текста — те же случаи, что `LyricsSourceTests.swift` и Rust-тесты `lyrics/mod.rs`. */
class LyricsParserTest {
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
        assertEquals(listOf("Раз", "Два [00:03.00] не тег"), l.map { it.text }) // пустая строка в начале убрана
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
