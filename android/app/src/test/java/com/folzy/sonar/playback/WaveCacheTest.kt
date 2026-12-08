package com.folzy.sonar.playback

import com.folzy.sonar.core.downloads.DownloadFetcher
import com.folzy.sonar.core.downloads.DownloadSource
import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.downloads.NetworkState
import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Кэш волны с фальшивым загрузчиком: что качается, что удаляется, когда ничего не трогаем. */
class WaveCacheTest {
    private lateinit var directory: File
    private lateinit var scope: CoroutineScope
    private val network = MutableStateFlow(NetworkState.of(hasInternet = true, notMetered = true))
    private val fetcher = FakeFetcher()
    private val manual = HashSet<String>()
    private var offline = false

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("wave-cache-test").toFile().resolve("WaveCache")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        directory.parentFile?.deleteRecursively()
    }

    private class FakeFetcher : DownloadFetcher {
        val fetched = ConcurrentLinkedQueue<String>()
        val running = AtomicInteger()
        val peak = AtomicInteger()

        @Volatile
        var holdMs = 0L

        override suspend fun source(track: Track) = DownloadSource("https://example.com/${track.ref}", "mp3", "MP3 320")

        override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) {
            val now = running.incrementAndGet()
            peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            try {
                if (holdMs > 0) delay(holdMs)
                destination.parentFile?.mkdirs()
                destination.writeBytes("ID3".toByteArray())
                fetched.add(url.substringAfterLast('/'))
            } finally {
                running.decrementAndGet()
            }
        }
    }

    private fun track(ref: String) = Track(ref = ref, title = ref, artist = "a", durationMs = 1000)

    private fun cache(): WaveCache {
        val store = DownloadStore(fetcher, directory, scope, mayStart = { true }, isOffline = { false }, io = Dispatchers.IO, fetchesCovers = false).also { it.load() }
        return WaveCache(
            store = store,
            network = network,
            downloadedRefs = { manual },
            enabled = { true },
            scope = scope,
            isOffline = { offline },
            pumpDelayMs = 10,
        )
    }

    private fun poll(condition: () -> Boolean) = runBlocking {
        repeat(500) {
            if (condition()) return@runBlocking
            delay(10)
        }
        throw AssertionError("не дождались")
    }

    private fun settle() = runBlocking { delay(150) }

    @Test
    fun downloadsUpcomingOnUnmeteredNetworkAndExposesFiles() {
        val cache = cache()

        cache.update(listOf(track("a"), track("b")), current = track("now"), isWave = true, enabled = true)

        poll { cache.has("a") && cache.has("b") }
        assertTrue(cache.localFile("a")!!.exists())
        assertEquals("MP3 320 · офлайн", cache.quality("a"))
        assertEquals(setOf("a", "b"), cache.tracks.map { it.ref }.toSet())
        assertNull(cache.localFile("zzz"))
        assertNull(cache.quality("zzz"))
    }

    @Test
    fun waitsOnMeteredNetworkAndStartsWhenUnmeteredComesBack() {
        network.value = NetworkState.of(hasInternet = true, notMetered = false)
        val cache = cache()

        cache.update(listOf(track("a")), current = null, isWave = true, enabled = true)
        settle()
        assertFalse(cache.has("a"))

        network.value = NetworkState.of(hasInternet = true, notMetered = true)
        poll { cache.has("a") }
    }

    @Test
    fun neverRunsMoreThanParallelDownloads() {
        fetcher.holdMs = 60
        val cache = cache()

        cache.update((1..6).map { track("t$it") }, current = null, isWave = true, enabled = true)

        poll { (1..6).all { cache.has("t$it") } }
        assertTrue(fetcher.peak.get() <= WaveCachePlan.PARALLEL, "peak = ${fetcher.peak.get()}")
    }

    @Test
    fun evictsPlayedAndKeepsCurrentAndWindow() {
        val cache = cache()
        cache.update(listOf(track("a"), track("b"), track("c")), current = track("now"), isWave = true, enabled = true)
        poll { cache.has("a") && cache.has("b") && cache.has("c") }

        cache.update(listOf(track("c")), current = track("b"), isWave = true, enabled = true)

        assertFalse(cache.has("a"))
        assertTrue(cache.has("b"))
        assertTrue(cache.has("c"))
        assertFalse(cache.localFile("a")?.exists() ?: false)
    }

    @Test
    fun skipsTracksDownloadedByHandAndDoesNotRetryAttempted() {
        manual.add("hand")
        val cache = cache()

        cache.update(listOf(track("hand"), track("a")), current = null, isWave = true, enabled = true)
        poll { cache.has("a") }
        cache.update(listOf(track("hand"), track("a")), current = null, isWave = true, enabled = true)
        settle()

        assertFalse(cache.has("hand"))
        assertEquals(listOf("a"), fetcher.fetched.toList())
    }

    @Test
    fun disabledClearsEverything() {
        val cache = cache()
        cache.update(listOf(track("a")), current = null, isWave = true, enabled = true)
        poll { cache.has("a") }

        cache.update(emptyList(), current = null, isWave = false, enabled = false)

        assertFalse(cache.has("a"))
        assertTrue(cache.tracks.isEmpty())
    }

    @Test
    fun notWaveKeepsCacheForNextWave() {
        val cache = cache()
        cache.update(listOf(track("a")), current = null, isWave = true, enabled = true)
        poll { cache.has("a") }

        cache.update(listOf(track("x")), current = null, isWave = false, enabled = true)
        settle()

        assertTrue(cache.has("a"))
        assertFalse(cache.has("x"))
    }

    @Test
    fun offlineModeNeitherFetchesNorEvicts() {
        val cache = cache()
        cache.update(listOf(track("a")), current = null, isWave = true, enabled = true)
        poll { cache.has("a") }

        offline = true
        cache.update(listOf(track("b")), current = null, isWave = true, enabled = true)
        settle()

        assertTrue(cache.has("a"))
        assertFalse(cache.has("b"))
        assertNotNull(cache.localFile("a"))
    }

    @Test
    fun isOnlineFollowsNetwork() {
        val cache = cache()
        assertTrue(cache.isOnline)

        network.value = NetworkState.of(hasInternet = false, notMetered = false)

        assertFalse(cache.isOnline)
    }
}
