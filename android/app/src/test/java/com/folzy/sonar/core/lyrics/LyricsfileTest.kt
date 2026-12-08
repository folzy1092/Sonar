package com.folzy.sonar.core.lyrics

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/** `lyricsfile` из lrclib → enhanced-LRC, как ПК `lyrics/lyricsfile.rs` (общий пример — фикстура ПК). */
class LyricsfileTest {
    private fun fixture(): String {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val file = File(dir, "windows/src-tauri/src/lyrics/lyricsfile.fixture.json")
            if (file.exists()) return file.readText()
            dir = dir.parentFile
        }
        error("lyricsfile.fixture.json не найден выше ${File("").absolutePath}")
    }

    @Test
    fun `fixture matches pc`() {
        val cases = Json.parseToJsonElement(fixture()).jsonObject.getValue("cases").jsonArray
        assertTrue(cases.isNotEmpty())
        for (element in cases) {
            val case = element.jsonObject
            val expected = case.getValue("lrc").takeIf { it !is JsonNull }?.jsonPrimitive?.content
            assertEquals(expected, Lyricsfile.toLRC(case.getValue("lyricsfile").jsonPrimitive.content), case.getValue("name").jsonPrimitive.content)
        }
    }

    private val words = """
        version: '1.0'
        lines:
        - text: I've been
          start_ms: 27170
          end_ms: 28000
          words:
          - text: 'I''ve '
            start_ms: 27209
          - text: been
            start_ms: 27598
    """.trimIndent() + "\n"

    @Test
    fun `words reach the parser`() {
        val lrc = Lyricsfile.toLRC(words)
        assertEquals("[00:27.209]<00:27.209>I've <00:27.598>been<00:28.000>", lrc)
        val lines = LyricsParser.parseLRC(lrc.orEmpty(), 0.0)
        assertEquals(listOf("I've", "been"), lines.first().words.map { it.text })
        assertEquals(27.209, lines.first().start, 0.001)
    }

    @Test
    fun `record prefers word sync and falls back on broken lyricsfile`() {
        val good = Lrclib.Record.from(
            Json.parseToJsonElement(
                """{"trackName":"a","duration":100,"hasWordSync":true,"lyricsfile":${Json.encodeToString(String.serializer(), words)},"syncedLyrics":"[00:27.17]I've been"}""",
            ),
        )
        assertTrue(good.wordSynced)
        assertTrue(good.synced!!.startsWith("[00:27.209]<"))
        val broken = Lrclib.Record.from(
            Json.parseToJsonElement("""{"trackName":"a","hasWordSync":true,"lyricsfile":"lines:\n- text: x\n      bad: 1","syncedLyrics":"[00:01.00]x"}"""),
        )
        assertFalse(broken.wordSynced)
        assertEquals("[00:01.00]x", broken.synced)
        assertNull(Lyricsfile.toLRC("lines:\n- text: a\n  start_ms: 1000\n"))
    }

    @Test
    fun `same title beats word sync and word sync beats lines`() {
        val lines = Lrclib.Record("gates", 120.0, synced = "[00:01.00]lines", plain = null)
        val word = Lrclib.Record("gates", 120.0, synced = "[00:01.00]<00:01.00>w", plain = null, wordSynced = true)
        val otherWord = Lrclib.Record("gates live", 120.0, synced = "[00:01.00]<00:01.00>o", plain = null, wordSynced = true)
        assertEquals(word.synced, Lrclib.pick(listOf(lines, word), 120.0, "gates").synced)
        assertEquals(lines.synced, Lrclib.pick(listOf(otherWord, lines), 120.0, "gates").synced)
    }
}
