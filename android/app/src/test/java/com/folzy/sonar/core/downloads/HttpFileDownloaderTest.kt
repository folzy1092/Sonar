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

    /** Пути, которые отдают тело кусками по `Range` (как googlevideo): путь → весь файл. */
    private val ranged = HashMap<String, ByteArray>()
    private val rangeHeaders = java.util.Collections.synchronizedList(ArrayList<String>())

    /** Отдаёт на каждый `Range` на один байт меньше, чем просили, — «кусок пришёл неполным». */
    private var shortChunks = false

    @Before
    fun start() {
        OfflineFlag.set(false)
        dir = Files.createTempDirectory("file-downloader").toFile()
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    requested.add(path)
                    val full = ranged[path]
                    if (full != null) return rangeResponse(full, request.headers["Range"])
                    return routes[path] ?: MockResponse.Builder().code(404).build()
                }
            }
            start()
        }
    }

    private fun rangeResponse(full: ByteArray, header: String?): MockResponse {
        val match = header?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
            ?: return MockResponse.Builder().code(403).build()
        rangeHeaders.add(header)
        val first = match.groupValues[1].toInt()
        val last = minOf(match.groupValues[2].toInt(), full.size - 1)
        val end = if (shortChunks) last - 1 else last
        val body = okio.Buffer().write(full, first, end - first + 1)
        return MockResponse.Builder().code(206).body(body).build()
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
    fun queuedHlsIdentifiesManifestAndSegmentFailures() = run {
        serve("/segments.m3u8", "#EXTM3U\n#EXTINF:10,\nmissing.mp3\n")
        val file = File(dir, "out.part")
        for ((path, phase) in listOf("/absent" to DownloadPhase.Manifest, "/segments.m3u8" to DownloadPhase.Segment)) {
            val error = assertFailsWith<DownloadIssue> {
                downloader.fetch(DownloadSource(url(path), "mp3", "MP3", isHls = true), file)
            }
            assertEquals(phase, error.phase)
            assertFalse(file.exists())
        }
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

    // region YouTube: куски googlevideo

    private fun chunked(size: Long = 10, whole: Long) =
        HttpFileDownloader(chunkedLength = { whole }, chunk = size)

    @Test
    fun youTubeFileComesInChunksWithRangeHeaders() = run {
        val full = ByteArray(25) { it.toByte() }
        ranged["/yt.m4a"] = full
        val seen = ArrayList<Double>()
        val target = File(dir, "yt.m4a")

        chunked(whole = 25).download(url("/yt.m4a"), target) { seen.add(it) }

        assertEquals(full.toList(), target.readBytes().toList())
        assertEquals(listOf("bytes=0-9", "bytes=10-19", "bytes=20-24"), rangeHeaders)
        assertEquals(1.0, seen.last())
        assertEquals(seen.sorted(), seen, "прогресс не откатывается")
        assertTrue(seen.all { it in 0.0..1.0 }, "$seen")
    }

    @Test
    fun youTubeShortChunkFailsAndDeletesFile() = run {
        ranged["/yt.m4a"] = ByteArray(25) { 1 }
        shortChunks = true
        val target = File(dir, "yt.m4a")

        val error = assertFailsWith<ServiceError> { chunked(whole = 25).download(url("/yt.m4a"), target) }

        assertEquals(HttpFileDownloader.INCOMPLETE_YOUTUBE, error.message)
        assertFalse(target.exists())
    }

    @Test
    fun youTubeChunkErrorDeletesFile() = run {
        val target = File(dir, "yt.m4a")
        val error = assertFailsWith<HttpStatus> { chunked(whole = 25).download(url("/missing"), target) }
        assertEquals(404, error.code)
        assertFalse(target.exists())
    }

    @Test
    fun filesWithoutKnownLengthAreFetchedWholeWithoutRange() = run {
        routes["/a.mp3"] = MockResponse.Builder().code(200).body("ID3abc").build()
        val target = File(dir, "a.mp3")

        HttpFileDownloader(chunkedLength = { null }).download(url("/a.mp3"), target)

        assertEquals("ID3abc", target.readText())
        assertTrue(rangeHeaders.isEmpty())
    }

    @Test
    fun nonGoogleVideoLinksAreFetchedWholeEvenWithClen() = run {
        // по умолчанию в куски идут только https://*.googlevideo.com; MockWebServer — http://localhost
        routes["/a.m4a"] = MockResponse.Builder().code(200).body("0123456789").build()
        val target = File(dir, "a.m4a")

        downloader.download(url("/a.m4a") + "?clen=10", target)

        assertEquals("0123456789", target.readText())
        assertTrue(rangeHeaders.isEmpty())
    }

    // endregion
}
