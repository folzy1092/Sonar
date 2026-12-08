package com.folzy.sonar.core.lyrics

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Кэш текстов: срок хранения, «не найдено» на 30 минут, `prune` с Любимыми (как `LyricsCacheTests.swift`). */
class LyricsCacheTest {
    private lateinit var dir: File
    private lateinit var cache: LyricsCache
    private val day = 86_400_000L
    private val t0 = 1_700_000_000_000L

    @Before
    fun setUp() {
        dir = File.createTempFile("lyrics-cache", "").also { it.delete(); it.mkdirs() }
        cache = LyricsCache(dir)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun lyrics(text: String = "Строка") = Lyrics.build(
        listOf(LyricLine(0, 1.0, 2.0, text, emptyList())),
        synced = true,
        source = "lrclib",
    )

    @Test
    fun `put and lookup round trip`() {
        cache.put("sc:1", lyrics(), t0)
        val cached = cache.lookup("sc:1", t0 + 1000)
        assertIs<LyricsCache.Cached.Text>(cached)
        assertEquals(lyrics(), cached.lyrics)
        assertNull(cache.lookup("sc:2", t0))
    }

    @Test
    fun `file name is safe for any ref`() {
        assertEquals("sc%3A123.json", cache.file("sc:123").name)
        assertEquals("local%3A%2Fa%2Fb.json", cache.file("local:/a/b").name)
        assertEquals("%D1%82.json", cache.file("т").name)
        assertEquals(dir, cache.file("../x").parentFile)
    }

    @Test
    fun `not found is fresh for 30 minutes then asks again`() {
        cache.put("sc:1", null, t0)
        assertEquals(LyricsCache.Cached.NotFound, cache.lookup("sc:1", t0 + 29 * 60_000))
        assertNull(cache.lookup("sc:1", t0 + LyricsCache.RECHECK_MS))
        // запись не пропала: офлайн её всё ещё можно прочесть
        assertNotNull(cache.get("sc:1", t0 + LyricsCache.RECHECK_MS))
    }

    @Test
    fun `hit extends the keeping time`() {
        cache.put("sc:1", lyrics(), t0)
        cache.get("sc:1", t0 + 6 * day)
        assertEquals(0, cache.prune(t0 + 12 * day) { false }) // с показа прошло 6 дней
        assertEquals(1, cache.prune(t0 + 14 * day) { false }) // 8 дней — не Любимый
    }

    @Test
    fun `prune keeps liked longer and drops very old`() {
        cache.put("sc:old", lyrics(), t0)
        cache.put("sc:liked", lyrics(), t0)
        cache.put("sc:fresh", lyrics(), t0 + 9 * day)
        val liked = { ref: String -> ref == "sc:liked" }
        assertEquals(1, cache.prune(t0 + 10 * day, liked))
        assertNull(cache.get("sc:old", t0 + 10 * day))
        assertNotNull(cache.get("sc:liked", t0 + 10 * day))
        // через 15 дней без показа уходит и Любимый (get выше продлил срок до t0 + 10 дней), и свежий не из Любимых
        assertEquals(2, cache.prune(t0 + 25 * day, liked))
    }

    @Test
    fun `prune removes broken files and leftovers`() {
        cache.put("sc:1", lyrics(), t0)
        File(dir, "broken.json").writeText("{not json")
        File(dir, "x.json.tmp").writeText("half")
        assertEquals(2, cache.prune(t0 + 1000) { false })
        assertTrue(cache.file("sc:1").exists())
    }

    @Test
    fun `prune on missing directory is zero`() {
        assertEquals(0, LyricsCache(File(dir, "nope")).prune(t0) { false })
    }

    @Test
    fun `remove deletes the entry`() {
        cache.put("sc:1", lyrics(), t0)
        cache.remove("sc:1")
        assertNull(cache.get("sc:1", t0))
    }

    @Test
    fun `parallel writes of one track leave a valid file and no temp files`() {
        val threads = (1..8).map { n ->
            Thread { repeat(25) { cache.put("sc:1", lyrics("Строка $n"), t0) } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        val cached = cache.lookup("sc:1", t0)
        assertIs<LyricsCache.Cached.Text>(cached)
        assertEquals(listOf("sc%3A1.json"), dir.list()!!.toList())
    }

    @Test
    fun `each write uses its own temp name`() {
        cache.put("sc:1", lyrics(), t0)
        cache.put("sc:1", lyrics("Другая"), t0)
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }
}
