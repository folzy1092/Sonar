package com.folzy.sonar.core.share

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Test

class LyricCardLayoutTest {
    private val measure: (String, Int) -> Float = { text, px -> text.codePointCount(0, text.length) * px * .5f }

    @Test fun stalePublishedPlaybackCannotAdmitOrExportAcrossImmediateBoundary() {
        assertTrue(LyricCardSelection.currentGeneration(7, 7, 7))
        assertFalse(LyricCardSelection.currentGeneration(7, 7, 8))
        assertFalse(LyricCardSelection.currentGeneration(7, 8, 8))
        assertTrue(LyricCardSelection.currentOwner(31, 31, 7, 7))
        assertFalse(LyricCardSelection.currentOwner(31, 31, 7, 8))
        assertFalse(LyricCardSelection.currentOwner(31, 32, 7, 7))
    }

    @Test fun stalePermissionOrDispatcherHopDoesNotOpenAnyExternalOutput() {
        var opened = 0
        assertFailsWith<IllegalStateException> {
            LyricCardWrite.external(current = { false }) { opened++ }
        }
        assertEquals(0, opened)
        LyricCardWrite.external(current = { true }) { opened++ }
        assertEquals(1, opened)
    }

    @Test fun staleAfterPendingInsertDiscardsOnlyOurItemWithoutWritingOrPublishing() {
        var live = true
        val trace = mutableListOf<String>()
        assertFailsWith<IllegalStateException> {
            LyricCardWrite.pending(
                current = { live },
                create = { trace += "insert"; live = false; 42 },
                write = { trace += "write:$it" },
                publish = { trace += "publish:$it" },
                discard = { trace += "discard:$it" },
            )
        }
        assertEquals(listOf("insert", "discard:42"), trace)
    }

    @Test fun staleAfterPendingWriteCannotPublishAndDiscardsOwnRow() {
        var live = true
        val trace = mutableListOf<String>()
        assertFailsWith<IllegalStateException> {
            LyricCardWrite.pending(
                current = { live },
                create = { trace += "insert"; 42 },
                write = { trace += "write:$it"; live = false },
                publish = { trace += "publish:$it" },
                discard = { trace += "discard:$it" },
            )
        }
        assertEquals(listOf("insert", "write:42", "discard:42"), trace)
    }

    @Test fun livePendingRowPublishesOnceAndNeverDeletes() {
        val trace = mutableListOf<String>()
        LyricCardWrite.pending(
            current = { true },
            create = { trace += "insert"; 42 },
            write = { trace += "write:$it" },
            publish = { trace += "publish:$it" },
            discard = { trace += "discard:$it" },
        )
        assertEquals(listOf("insert", "write:42", "publish:42"), trace)
    }

    @Test fun formatsMatchPhoneCard() {
        assertEquals(1080 to 1350, LyricCardLayout.Format.Feed.let { it.width to it.height })
        assertEquals(1080 to 1920, LyricCardLayout.Format.Story.let { it.width to it.height })
    }

    @Test fun picksFourInSourceOrderAndTogglesOff() {
        val lines = listOf("Один", "Два", "", "Четыре", "Пять", "Шесть", "Семь")
        var picked = emptyList<Int>()
        for (index in listOf(5, 1, 2, 0, 3, 4, 6, 100)) picked = LyricCardSelection.toggle(picked, index, lines)
        assertEquals(listOf(0, 1, 3, 5), picked)
        assertEquals(listOf("Один", "Два", "Четыре", "Шесть"), LyricCardSelection.texts(picked, lines))
        assertEquals(listOf(0, 3, 5), LyricCardSelection.toggle(picked, 1, lines))
    }

    @Test fun selectionOnlyUsesRealNonblankRows() {
        assertEquals(listOf("Sample"), LyricCardSelection.texts(listOf(1, 3, 1, -3, 0), listOf("  ", "Sample", "Another")))
        assertEquals(emptyList(), LyricCardSelection.toggle(emptyList(), 0, listOf(" \n")))
    }

    @Test fun shortLinesKeepFourAndMaximumSize() {
        val result = LyricCardLayout.layout(listOf("Один", "Два", "", "Три", "Четыре"), LyricCardLayout.Format.Feed, measure)
        assertEquals(76, result.size)
        assertEquals(listOf(listOf("Один"), listOf("Два"), listOf("Три"), listOf("Четыре")), result.verses)
        assertFalse(result.truncated)
    }

    @Test fun longCjkTextRespectsBudgetAndEllipsisInBothFormats() {
        for (format in LyricCardLayout.Format.entries) {
            val result = LyricCardLayout.layout(listOf("測試".repeat(900)), format, measure)
            assertTrue(result.truncated)
            assertEquals(format.minSize, result.size)
            assertEquals(format.maxRows, result.verses.sumOf { it.size })
            assertTrue(result.verses.last().last().endsWith("…"))
            assertTrue(result.verses.flatten().all { measure(it, result.size) <= LyricCardLayout.textWidth })
        }
    }

    @Test fun wrappingKeepsShortPrefixAndDoesNotSplitEmoji() {
        val text = "первое и второе третье четвёртое"
        val rows = LyricCardLayout.wrap(text, 20, 120f, measure)
        assertTrue(rows.none { it.endsWith(" и") })
        val joined = "👩‍🔬"
        val graphemes = LyricCardLayout.wrap(joined.repeat(8), 20, 60f, measure)
        assertEquals(joined.repeat(8), graphemes.joinToString(""))
        assertTrue(graphemes.all { it.length % joined.length == 0 })
    }

    @Test fun blankAndExcessLinesHaveExplicitResult() {
        assertEquals(emptyList(), LyricCardLayout.layout(listOf(" ", "\t"), LyricCardLayout.Format.Feed, measure).verses)
        val result = LyricCardLayout.layout(List(5) { "Synthetic $it" }, LyricCardLayout.Format.Feed, measure)
        assertEquals(4, result.verses.size)
        assertTrue(result.truncated)
    }
}
