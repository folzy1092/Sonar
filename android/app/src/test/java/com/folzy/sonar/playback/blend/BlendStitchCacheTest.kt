package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.model.StreamSource
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Склеенные файлы HLS SoundCloud для сведения (docs/BLEND.md §13) — порт `ios/SonarTests/BlendStitchCacheTests.swift`:
// кэш на диске (имя из ref, повторная укладка заменяет, вытеснение давно не игравших), кого вытеснять, когда дек берёт
// файл вместо потока, когда склеивать заранее.

class BlendStitchCacheTest {
    private lateinit var dir: File
    private lateinit var scratch: File

    @Before
    fun setUp() {
        scratch = Files.createTempDirectory("blend-stitch-test").toFile()
        dir = File(scratch, "cache")
    }

    @After
    fun tearDown() {
        scratch.deleteRecursively()
    }

    private fun temp(bytes: Int, ext: String = "mp3"): File {
        val file = File(scratch, "src-${System.nanoTime()}.$ext")
        file.writeBytes(ByteArray(bytes) { 7 })
        return file
    }

    private fun age(file: File, seconds: Long) {
        file.setLastModified(System.currentTimeMillis() - seconds * 1000)
    }

    // MARK: диск

    @Test
    fun putMovesFileAndFindsItByRef() {
        val cache = BlendStitchCache(dir)
        val src = temp(10, "m4a")
        val placed = cache.put("sc:1", src)
        assertFalse(src.exists())
        assertEquals("m4a", placed.extension)
        assertEquals(placed.name, cache.localFile("sc:1")?.name)
        assertNull(cache.localFile("sc_1"), "sc:1 и sc_1 — разные файлы")
        assertEquals(10L, cache.totalBytes)
    }

    @Test
    fun stemsAreDistinctAndSafe() {
        assertNotEquals(BlendAnalysisFiles.stem("sc:1"), BlendAnalysisFiles.stem("sc_1"))
        assertFalse(BlendAnalysisFiles.stem("sc:1").contains(":"))
        assertFalse(BlendAnalysisFiles.stem("sc:1").endsWith(".json"))
    }

    @Test
    fun putAgainReplacesOldFileEvenWithOtherExtension() {
        val cache = BlendStitchCache(dir)
        cache.put("sc:1", temp(10, "mp3"))
        val second = cache.put("sc:1", temp(20, "m4a"))
        assertEquals(1, cache.entries().size)
        assertEquals(second.name, cache.localFile("sc:1")?.name)
        assertEquals(20L, cache.totalBytes)
    }

    @Test
    fun putEvictsLeastRecentlyUsedButKeepsNewFile() {
        val cache = BlendStitchCache(dir, limit = 25)
        val old = cache.put("sc:1", temp(10))
        val used = cache.put("sc:2", temp(10))
        age(old, 300)
        age(used, 200)
        cache.localFile("sc:2", touch = true)
        cache.put("sc:3", temp(10))
        assertNull(cache.localFile("sc:1"), "давно не брали — ушёл первым")
        assertNotNull(cache.localFile("sc:2"))
        assertNotNull(cache.localFile("sc:3"))
    }

    @Test
    fun oversizedNewFileStaysWhileOthersGo() {
        val cache = BlendStitchCache(dir, limit = 15)
        cache.put("sc:1", temp(10))
        cache.put("sc:2", temp(30))
        assertNull(cache.localFile("sc:1"))
        assertNotNull(cache.localFile("sc:2"), "только что склеенный не стираем, даже если он больше предела")
    }

    @Test
    fun removeAndClear() {
        val cache = BlendStitchCache(dir)
        cache.put("sc:1", temp(5))
        cache.put("sc:2", temp(5))
        cache.remove("sc:1")
        assertNull(cache.localFile("sc:1"))
        assertNotNull(cache.localFile("sc:2"))
        cache.clear()
        assertTrue(cache.entries().isEmpty())
        assertEquals(0L, cache.totalBytes)
    }

    @Test
    fun missingDirectoryIsEmpty() {
        assertTrue(BlendStitchCache(dir).entries().isEmpty())
        assertNull(BlendStitchCache(dir).localFile("sc:1"))
    }

    @Test
    fun fileWithoutExtensionIsStoredAsMp3() {
        val cache = BlendStitchCache(dir)
        val src = File(scratch, "plain")
        src.writeBytes(ByteArray(3))
        assertEquals("mp3", cache.put("sc:9", src).extension)
    }

    // MARK: вытеснение

    private fun entry(stem: String, bytes: Long, ago: Long) =
        BlendStitchEntry(stem, File("/tmp/$stem.mp3"), bytes, used = 1_000_000_000L - ago)

    @Test
    fun evictNothingUnderLimit() {
        assertEquals(emptyList(), BlendStitchPlan.evict(listOf(entry("a", 5, 10), entry("b", 5, 5)), limit = 10))
    }

    @Test
    fun evictOldestFirstUntilUnderLimit() {
        val entries = listOf(entry("new", 10, 1), entry("oldest", 10, 100), entry("mid", 10, 50))
        assertEquals(listOf("oldest", "mid"), BlendStitchPlan.evict(entries, limit = 15).map { it.stem })
        assertEquals(listOf("oldest"), BlendStitchPlan.evict(entries, limit = 20).map { it.stem })
    }

    @Test
    fun evictSkipsProtected() {
        val entries = listOf(entry("a", 10, 100), entry("b", 10, 50))
        assertEquals(listOf("b"), BlendStitchPlan.evict(entries, limit = 10, protect = setOf("a")).map { it.stem })
    }

    @Test
    fun defaultLimitIs400Mb() {
        assertEquals(400L * 1024 * 1024, BlendStitchPlan.LIMIT_BYTES)
    }

    // MARK: чем грузить дек

    @Test
    fun sourceIsStitchedFileForSoundCloudWithBlend() {
        val file = File("/tmp/sc_3a1.m4a")
        val source = BlendStitchPlan.source("sc:1", blendOn = true, fresh = false, stitched = file)
        assertEquals(StreamSource.File(file.toURI().toString(), "AAC"), source)
    }

    @Test
    fun sourceIsNilOtherwise() {
        val file = File("/tmp/x.mp3")
        assertNull(BlendStitchPlan.source("sc:1", blendOn = false, fresh = false, stitched = file), "без сведения — поток")
        assertNull(BlendStitchPlan.source("sc:1", blendOn = true, fresh = true, stitched = file), "файл не открылся — поток")
        assertNull(BlendStitchPlan.source("ym:1", blendOn = true, fresh = false, stitched = file), "не SoundCloud")
        assertNull(BlendStitchPlan.source("sc:1", blendOn = true, fresh = false, stitched = null), "файла нет — поток")
    }

    @Test
    fun labelByExtension() {
        assertEquals("AAC", BlendStitchPlan.label(File("/a.m4a")))
        assertEquals("FLAC", BlendStitchPlan.label(File("/a.FLAC")))
        assertEquals("MP3", BlendStitchPlan.label(File("/a.mp3")))
        assertEquals("MP3", BlendStitchPlan.label(File("/a")))
    }

    // MARK: склеивать ли заранее

    private fun prefetch(
        ref: String = "sc:1",
        durationMs: Int = 200_000,
        offline: Boolean = false,
        mayDownload: Boolean = true,
        hasFile: Boolean = false,
        attempted: Boolean = false,
    ) = BlendStitchPlan.shouldPrefetch(ref, durationMs, offline, mayDownload, hasFile, attempted)

    @Test
    fun prefetchOnlyWhenNeededAndAllowed() {
        assertTrue(prefetch())
        assertFalse(prefetch(ref = "ym:1"), "у Яндекса прямой файл — склеивать нечего")
        assertFalse(prefetch(offline = true))
        assertFalse(prefetch(mayDownload = false), "«Только по Wi‑Fi» на сотовой")
        assertFalse(prefetch(hasFile = true))
        assertFalse(prefetch(attempted = true))
        assertFalse(prefetch(durationMs = BlendAnalysisFiles.MAX_DURATION_MS + 1), "микс на час не тянем")
    }
}
