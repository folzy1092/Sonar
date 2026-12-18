package com.folzy.sonar.playback.wave

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WaveStyleTest {
    private fun fixture(): List<List<String>> =
        File("../../docs/fixtures/wave-style.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }

    @Test
    fun sharedLanguageAndGenreFixture() {
        val rows = fixture()
        assertTrue(rows.size > 20)
        for (fields in rows) {
            assertEquals(7, fields.size)
            val original = WaveStyle.classify(fields[6].split('|'))
            val policy = WaveStyle.Policy(fields[1], fields[2])
            assertEquals(fields[5].toInt(), policy.rank(fields[3], fields[4], original) ?: -1, fields[0])
        }
    }

    @Test
    fun correctedOriginalReplacesOldLanguage() {
        val rows = fixture()
        fun lines(key: String) = rows.first { it[0] == key }[6].split('|')
        val memo = WaveStyle.Memo()
        assertEquals(WaveStyle.Language.Primary(0), memo.assess("sc:777", lines("en-60-40")))
        assertEquals(WaveStyle.Language.Primary(1), memo.assess("sc:777", lines("ru-60-40")))
        assertEquals(WaveStyle.Language.Unknown, memo.assess("sc:777", emptyList()))
    }

    /** Тот же разбор — в wave_style.rs и WaveStyleTests.swift. */
    @Test
    fun apostrophesStayInsideWordsInOneForm() {
        assertEquals(listOf("я", "пам’ятаю", "пам’ятаю", "і", "пам’ятаю", "rock’n’roll", "l’amour", "тихо", "ночи"), WaveStyle.tokens("Я пам'ятаю, памʼятаю і ПАМ’ЯТАЮ — 'rock'n'roll' l’amour ''тихо'' 42ночи"))
    }
}
