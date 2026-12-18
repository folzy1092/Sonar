package com.folzy.sonar.core.blend

import com.folzy.sonar.core.lyrics.LyricLine
import com.folzy.sonar.core.lyrics.LyricWord
import com.folzy.sonar.core.lyrics.Lyrics
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Test

/** Общие векторы с Windows (`vocal-cues.test.ts`) и iOS: где в треке поют — по синхронному тексту. */
class BlendVocalCuesTest {
    @Serializable private data class Word(val time: Double, val duration: Double, val isBackground: Boolean)
    @Serializable private data class Line(
        val time: Double?, val duration: Double, val text: String, val isBackground: Boolean,
        val agent: String? = null, val words: List<Word>? = null,
    )
    @Serializable private data class Span(val startMs: Double, val endMs: Double, val role: String)
    @Serializable private data class Expected(val confidence: Double, val spans: List<Span>)
    @Serializable private data class Vector(
        val name: String, val synced: Boolean, val offsetSec: Double, val durationMs: Double,
        val lines: List<Line>, val expected: Expected?,
    )
    @Serializable private data class Fixture(val cases: List<Vector>)

    private fun load(): Fixture {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "windows/src/player/blend/vocal-cues.fixture.json") }
            .first { it.isFile }
        return Json.decodeFromString<Fixture>(file.readText())
    }

    private fun lines(v: Vector) = v.lines.map { l ->
        BlendVocalCues.Line(
            time = l.time ?: Double.NaN, duration = l.duration, text = l.text, isBackground = l.isBackground,
            words = l.words.orEmpty().map { BlendVocalCues.Line.Word(it.time, it.duration, it.isBackground) },
        )
    }

    private fun check(name: String, got: BlendVocalTiming?, expected: Expected?) {
        if (expected == null) return assertNull(got, name)
        val timing = assertNotNull(got, name)
        assertEquals(expected.confidence, timing.confidence, name)
        assertEquals(expected.spans.size, timing.spans.size, name)
        for ((s, e) in timing.spans.zip(expected.spans)) {
            assertEquals(e.role, s.role.name.lowercase(), name)
            assertEquals(e.startMs, s.startMs, 1e-6, name)
            assertEquals(e.endMs, s.endMs, 1e-6, name)
        }
    }

    @Test
    fun sharedVocalCueVectors() {
        val fixture = load()
        assertTrue(fixture.cases.isNotEmpty())
        for (v in fixture.cases) {
            val got = if (v.synced) BlendVocalCues.timing(lines(v), v.offsetSec, v.durationMs) else null
            check(v.name, got, v.expected)
        }
    }

    /** Текст телефона (начало и конец) даёт то же, что строки Windows (начало и длительность). */
    @Test
    fun phoneLyricsMapToTheSameLines() {
        val v = load().cases.first { it.name.startsWith("Word timing") }
        val lyrics = Lyrics.build(
            v.lines.mapIndexed { i, l ->
                val start = l.time ?: Double.NaN
                LyricLine(
                    id = i, start = start, end = start + l.duration, text = l.text, isBackground = l.isBackground,
                    words = l.words.orEmpty().map { LyricWord(it.time, it.time + it.duration, "w", isBackground = it.isBackground) },
                )
            },
            synced = true, source = Lyrics.LRCLIB,
        )
        check(v.name, BlendVocalCues.timing(lyrics, v.offsetSec, v.durationMs), v.expected)
        assertNull(BlendVocalCues.timing(lyrics.copy(synced = false), 0.0, v.durationMs))
    }

    @Test
    fun tokensMatchWindows() {
        assertEquals(listOf("full", "width", "line", "2024"), BlendVocalCues.tokens("Ｆｕｌｌ ｗｉｄｔｈ ＬＩＮＥ ２０２４"))
        assertEquals(listOf("пам", "ятаю", "ой", "ой"), BlendVocalCues.tokens("Пам’ятаю, ой-ой!"))
        assertEquals(emptyList(), BlendVocalCues.tokens("…!?"))
    }
}
