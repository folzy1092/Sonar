package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendBars
import com.folzy.sonar.core.blend.BlendPhrase
import com.folzy.sonar.core.blend.BLEND_ANALYSIS_VERSION
import com.folzy.sonar.core.blend.PhraseKind
import com.folzy.sonar.core.model.StreamSource
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Файлы анализа сведения (docs/BLEND.md §4.1) — порт `ios/SonarTests/BlendAnalysisStoreTests.swift`: разные ref —
// разные имена, запись читается обратно, чужой ref в файле не подхватывается, JSON с iPhone читается, откуда брать
// звук (HLS SoundCloud — склейкой), предел длины и тексты ошибок для `BlendView.failureText`.

class BlendAnalysisFilesTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(Files.createTempDirectory("blend-analysis-test").toFile(), "analysis")
    }

    @After
    fun tearDown() {
        dir.parentFile.deleteRecursively()
    }

    private fun sample(ref: String) = BlendAnalysis(
        version = BLEND_ANALYSIS_VERSION, ref = ref, durationMs = 180_000.0, startMs = 120.0, endMs = 179_500.0,
        bpm = 124.0, bpmConf = 0.8, beatMs = 60_000.0 / 124, firstBeatMs = 120.0, downbeat = 0, gridStable = true,
        key = 9, keyConf = 0.6, loudness = -9.5, localLufs = List(180) { -9.5 },
        bars = BlendBars(listOf(0.2, 0.9), listOf(0.1, 0.8), listOf(0.3, 0.5), listOf(0.4, 0.7), listOf(0, 65535), highAttack = listOf(0.2, 0.7)),
        phrases = listOf(BlendPhrase(0, PhraseKind.INTRO), BlendPhrase(16, PhraseKind.DROP)),
    )

    @Test
    fun namesAreSafeAndDistinct() {
        val a = BlendAnalysisFiles.name("sc:1")
        val b = BlendAnalysisFiles.name("sc_1")
        val c = BlendAnalysisFiles.name("local:/a/b.mp3")
        assertNotEquals(a, b)
        assertFalse(c.dropLast(5).contains("/"))
        assertFalse(a.contains(":"))
        assertTrue(a.endsWith(".json"))
        assertEquals("sc_3a1.json", a)
        assertEquals("sc-1.json", BlendAnalysisFiles.name("sc-1"))
        assertEquals("_43f.json", BlendAnalysisFiles.name("п"), "не ASCII — код")
    }

    @Test
    fun writeThenRead() {
        assertTrue(BlendAnalysisFiles.write(sample("sc:1"), dir))
        assertTrue(BlendAnalysisFiles.write(sample("ym:2"), dir))
        val found = BlendAnalysisFiles.read(listOf("sc:1", "ym:2", "yt:3"), dir)
        assertEquals(sample("sc:1"), found["sc:1"])
        assertEquals(sample("ym:2"), found["ym:2"])
        assertNull(found["yt:3"])
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") }, "временных файлов не осталось")
    }

    @Test
    fun foreignRefInFileIgnored() {
        dir.mkdirs()
        File(dir, BlendAnalysisFiles.name("sc:1")).writeText(sample("ym:9").toJson())
        assertTrue(BlendAnalysisFiles.read(listOf("sc:1"), dir).isEmpty())
    }

    @Test
    fun brokenFileIsJustMissing() {
        dir.mkdirs()
        File(dir, BlendAnalysisFiles.name("sc:1")).writeText("{not json")
        assertTrue(BlendAnalysisFiles.read(listOf("sc:1"), dir).isEmpty())
    }

    @Test
    fun jsonWrittenByIPhoneIsRead() {
        // iPhone опускает `key`, когда тональности нет, и пишет целые числа без «.0»
        val iphone = """
            {"version":1,"ref":"sc:7","durationMs":180000,"startMs":120,"endMs":179500,"bpm":124,"bpmConf":0.8,
             "beatMs":483.871,"firstBeatMs":120,"downbeat":2,"gridStable":false,"keyConf":0,"loudness":-9.5,
             "bars":{"energy":[0.2],"low":[0.1],"mid":[0.3],"onsets":[0.4]},
             "phrases":[{"bar":0,"kind":"intro"},{"bar":16,"kind":"outro"}]}
        """.trimIndent()
        dir.mkdirs()
        File(dir, BlendAnalysisFiles.name("sc:7")).writeText(iphone)

        val found = BlendAnalysisFiles.read(listOf("sc:7"), dir)["sc:7"]

        assertEquals(null, found?.key)
        assertEquals(124.0, found?.bpm)
        assertEquals(2, found?.downbeat)
        assertEquals(PhraseKind.OUTRO, found?.phrases?.last()?.kind)
    }

    @Test
    fun clearErasesDirectory() {
        BlendAnalysisFiles.write(sample("sc:1"), dir)
        BlendAnalysisFiles.clear(dir)
        assertFalse(dir.exists())
        assertTrue(BlendAnalysisFiles.read(listOf("sc:1"), dir).isEmpty())
    }

    @Test
    fun directoryIsUnderFilesDir() {
        assertEquals(File("/data/blend/analysis"), BlendAnalysisFiles.directory(File("/data")))
    }

    @Test
    fun fetchRoutesBySource() {
        val web = StreamSource.File("https://cdn.example/a.mp3", "MP3 320")
        val file = File("/tmp/a.mp3")
        val local = StreamSource.File(file.toURI().toString(), "MP3")
        val playlist = "https://cf-hls-media.sndcdn.com/playlist/a.m3u8"
        assertEquals(BlendAnalysisFetch.Direct(web.url), BlendAnalysisFetch.of(web, "ym:1"))
        assertEquals(BlendAnalysisFetch.Local(file), BlendAnalysisFetch.of(local, "sc:1"))
        assertEquals(BlendAnalysisFetch.Stitch, BlendAnalysisFetch.of(StreamSource.Hls(playlist, "AAC 160"), "sc:1"))
        assertEquals(BlendAnalysisFetch.Unsupported, BlendAnalysisFetch.of(StreamSource.Hls(playlist, "HLS"), "yt:abc"))
    }

    @Test
    fun badFileUrlFallsBackToDirect() {
        val odd = StreamSource.File("file:///a b|c", "MP3")
        assertEquals(BlendAnalysisFetch.Direct(odd.url), BlendAnalysisFetch.of(odd, "sc:1"))
    }

    @Test
    fun longMixIsSkipped() {
        assertFalse(BlendAnalysisFiles.isTooLong(0))
        assertFalse(BlendAnalysisFiles.isTooLong(BlendAnalysisFiles.MAX_DURATION_MS))
        assertTrue(BlendAnalysisFiles.isTooLong(BlendAnalysisFiles.MAX_DURATION_MS + 1))
        assertEquals(20 * 60 * 1000, BlendAnalysisFiles.MAX_DURATION_MS)
        assertEquals(60L * 1024 * 1024, BlendAnalysisFiles.MAX_DOWNLOAD_BYTES)
    }

    @Test
    fun errorTextsMatchWhatViewExpects() {
        val raws = BlendAnalysisError.entries.map { BlendAnalysisException(it).message }
        assertEquals(listOf("noTrack", "hls", "offline", "tooBig", "tooLong", "decode"), raws)
    }
}
