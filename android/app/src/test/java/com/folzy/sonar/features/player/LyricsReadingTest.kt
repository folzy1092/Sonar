package com.folzy.sonar.features.player

import com.folzy.sonar.core.lyrics.LyricLine
import com.folzy.sonar.core.lyrics.Lyrics
import com.folzy.sonar.playback.LyricsLoop
import com.folzy.sonar.playback.LyricsTarget
import org.junit.Assert.*
import org.junit.Test

class LyricsReadingTest {
    private val target = LyricsTarget("one", 4, "demo", 9_000, 12, 7)
    private val lyrics = Lyrics.build(
        listOf(0.0 to "Фрагмент", 2.0 to "Б", 2.0 to "В", 4.0 to "", 6.0 to "ФРАГМЕНТ")
            .map { (s, text) -> LyricLine(0, s, s + 4, text, emptyList()) },
        synced = true, source = "Test",
    )

    @Test fun repeatedMatchesHaveSeparatePositionsAndWrapWithOrWithoutTiming() {
        for (synced in listOf(true, false)) {
            val reading = LyricsReading(query = " фраг ")
            val found = reading.matches(lyrics.copy(synced = synced))
            assertEquals(listOf(0, 4), found)
            assertEquals(4, found[reading.move(-1, found.size).hit])
            assertEquals(0, reading.move(1, found.size).move(1, found.size).hit)
            assertEquals(emptyList<Int>(), reading.copy(query = " ").matches(lyrics))
            assertEquals(reading, reading.move(-1, 0))
        }
    }

    @Test fun selectionCanReverseThenRestartAndIncludesSimultaneousVoices() {
        val selected = LyricsReading(selecting = true).choose(2).choose(0)
        val span = selected.selection!!
        assertEquals(0..2, span.range)
        assertEquals(LyricsLoop(target, 0, 3_750), span.loop(lyrics, target, 0.25))
        assertEquals(LyricsLoop(target, 2_500, 4_500), LyricsSelection(1).loop(lyrics, target, -0.5))
        assertEquals(LyricsLoop(target, 6_000, 9_000), selected.choose(4).selection!!.loop(lyrics, target, 0.0))
        assertNull(span.loop(lyrics.copy(synced = false), target, 0.0))
        assertNull(span.loop(lyrics, null, 0.0))
        assertNull(span.loop(lyrics, target, 7.0))
        assertNull(LyricsSelection(9).loop(lyrics, target, 0.0))
    }

    @Test fun transportOnlyRewindsTheActiveInstanceAtItsBoundary() {
        val loop = LyricsLoop(target, 100, 600)
        val seeks = mutableListOf<Long>()
        fun seek(ms: Long) { seeks += ms }
        assertFalse(loop.rewind(loop, target, true, 599, ::seek))
        assertFalse(loop.rewind(loop, target, false, 600, ::seek))
        assertTrue(loop.rewind(loop, target, true, 600, ::seek))
        assertTrue(loop.rewind(loop, target, true, 601, ::seek))
        assertFalse(loop.rewind(null, target, true, 601, ::seek))
        assertFalse(loop.rewind(loop.copy(), target, true, 601, ::seek))
        for (other in listOf(null, target.copy(ref = "other"), target.copy(epoch = 33), target.copy(position = 7),
            target.copy(owner = 9), target.copy(context = "room"), target.copy(durationMs = 8000))) {
            assertFalse(loop.rewind(loop, other, true, 610, ::seek))
        }
        assertFalse(loop.copy(endMs = 12_000).validFor(target))
        assertFalse(loop.copy(endMs = 100).validFor(target))
        assertFalse(loop.copy(startMs = -10).validFor(target))
        assertEquals(listOf(100L, 100L), seeks)
    }
}
