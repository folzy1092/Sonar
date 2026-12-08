package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.HttpStatus
import com.folzy.sonar.core.net.OfflineException
import com.folzy.sonar.core.net.OfflineFlag
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Скачивание файла и склейка HLS на `MockWebServer` (`docs/OFFLINE.md` §8.1) — порт `FileDownloader` / `fetchHLS`. */
class HttpFileDownloaderTest {
    private lateinit var server: MockWebServer
    private lateinit var dir: File
    private val routes = HashMap<String, MockResponse>()
    private val requested = java.util.Collections.synchronizedList(ArrayList<String>())
    private val downloader = HttpFileDownloader()

    @Before
    fun start() {
        OfflineFlag.set(false)
        dir = Files.createTempDirectory("file-downloader").toFile()
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    requested.add(path)
                    return routes[path] ?: MockResponse.Builder().code(404).build()
                }
            }
            start()
        }
    }

    @After
    fun stop() {
        OfflineFlag.set(false)
        server.close()
        dir.deleteRecursively()
    }

    private fun url(path: String) = server.url(path).toString()

    private fun serve(path: String, body: String, code: Int = 200) {
        routes[path] = MockResponse.Builder().code(code).body(body).build()
    }

    private fun run(block: suspend () -> Unit) = runBlocking { block() }

    @Test
    fun downloadsFileWithProgress() = run {
        serve("/a.mp3", "ID3" + "x".repeat(200_000))
        val seen = ArrayList<Double>()
        val target = File(dir, "a.mp3")

        downloader.download(url("/a.mp3"), target) { seen.add(it) }

        assertEquals(3L + 200_000, target.length())
        assertTrue(seen.isNotEmpty() && seen.last() == 1.0 && seen.all { it in 0.0..1.0 }, "$seen")
    }

    @Test
    fun httpErrorDeletesFileAndSurfacesStatus() = run {
        val target = File(dir, "gone.mp3")
        val error = assertFailsWith<HttpStatus> { downloader.download(url("/nope"), target) }
        assertEquals(404, error.code)
        assertFalse(target.exists())
    }

    @Test
    fun offlineNeverReachesServer() = run {
        serve("/a.mp3", "ID3")
        OfflineFlag.set(true)
        assertFailsWith<OfflineException> { downloader.download(url("/a.mp3"), File(dir, "a.mp3")) }
        assertTrue(requested.isEmpty(), "ни байта в сеть")
    }

    @Test
    fun hlsMp3SegmentsAreGluedInOrder() = run {
        serve("/p.m3u8", "#EXTM3U\n#EXTINF:10,\ns0.mp3\n#EXTINF:10,\ns1.mp3\n#EXT-X-ENDLIST\n")
        serve("/s0.mp3", "ID3-AAA")
        serve("/s1.mp3", "-BBB")
        val seen = ArrayList<Double>()
        val target = File(dir, "out.mp3")

        downloader.fetchHls(url("/p.m3u8"), target) { seen.add(it) }

        assertEquals("ID3-AAA-BBB", target.readText())
        assertEquals(1.0, seen.last())
        assertEquals(seen.sorted(), seen, "прогресс не откатывается")
    }

    @Test
    fun hlsFragmentedMp4StartsWithInit() = run {
        serve("/p.m3u8", "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:6,\nseg1.m4s\n#EXTINF:6,\nseg2.m4s\n")
        serve("/init.mp4", "INIT")
        serve("/seg1.m4s", "one")
        serve("/seg2.m4s", "two")
        val target = File(dir, "out.m4a")

        downloader.fetchHls(url("/p.m3u8"), target)

        assertEquals("INITonetwo", target.readText())
    }

    @Test
    fun hlsMasterPlaylistFollowsFirstVariant() = run {
        serve("/master.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=128000\nlow/index.m3u8\n")
        serve("/low/index.m3u8", "#EXTM3U\n#EXTINF:10,\nseg.mp3\n")
        serve("/low/seg.mp3", "MP3DATA")
        val target = File(dir, "out.mp3")

        downloader.fetchHls(url("/master.m3u8"), target)

        assertEquals("MP3DATA", target.readText())
    }

    @Test
    fun hlsEncryptedOrEmptyCannotBeDownloaded() = run {
        serve("/enc.m3u8", "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:10,\n0.mp3\n")
        serve("/ts.m3u8", "#EXTM3U\n#EXTINF:10,\n0.ts\n")
        for (path in listOf("/enc.m3u8", "/ts.m3u8")) {
            val target = File(dir, "out.mp3")
            val error = assertFailsWith<ServiceError> { downloader.fetchHls(url(path), target) }
            assertEquals(CANNOT_DOWNLOAD, error.message)
            assertFalse(target.exists())
        }
    }

    @Test
    fun hlsBrokenSegmentDeletesPartialFile() = run {
        serve("/p.m3u8", "#EXTM3U\n#EXTINF:10,\ns0.mp3\n#EXTINF:10,\nmissing.mp3\n")
        serve("/s0.mp3", "ID3")
        val target = File(dir, "out.mp3")
        assertFailsWith<HttpStatus> { downloader.fetchHls(url("/p.m3u8"), target) }
        assertFalse(target.exists())
    }

    @Test
    fun fetchPicksHlsOrPlainBySource() = run {
        serve("/p.m3u8", "#EXTM3U\n#EXTINF:10,\ns0.mp3\n")
        serve("/s0.mp3", "SEG")
        serve("/plain.mp3", "PLAIN")
        val hls = File(dir, "h.mp3")
        val plain = File(dir, "p.mp3")

        downloader.fetch(DownloadSource(url("/p.m3u8"), "mp3", "MP3", isHls = true), hls)
        downloader.fetch(DownloadSource(url("/plain.mp3"), "mp3", "MP3"), plain)

        assertEquals("SEG", hls.readText())
        assertEquals("PLAIN", plain.readText())
    }

    /** Очередь «Скачать» целиком: ссылка → файл на диске → запись в список (без сети наружу). */
    @Test
    fun storeDownloadsTrackThroughHttpToFile() {
        serve("/sc_1", "ID3" + "y".repeat(5000))
        val fetcher = object : DownloadFetcher {
            override suspend fun source(track: Track) = DownloadSource(url("/${track.ref.replace(':', '_')}"), "mp3", "MP3 128")

            override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) =
                downloader.download(url, destination, progress)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = DownloadStore(fetcher, File(dir, "Downloads"), scope, fetchesCovers = false).also { it.load() }
            store.download(Track(ref = "sc:1", title = "t", artist = "a", durationMs = 1000))
            runBlocking {
                repeat(500) {
                    if (store.isDownloaded("sc:1")) return@repeat
                    delay(10)
                }
            }
            assertTrue(store.isDownloaded("sc:1"))
            val file = store.localFile("sc:1")!!
            assertEquals("sc_1.mp3", file.name)
            assertEquals(3L + 5000, file.length())
            assertEquals("MP3 128", store.quality("sc:1"))
        } finally {
            scope.cancel()
        }
    }
}
