package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BLEND_ANALYSIS_VERSION
import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.downloads.DownloadSource
import com.folzy.sonar.core.downloads.HttpFileDownloader
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest

// Расчёт анализа сведения (docs/BLEND.md §4.1, §13) — порт `compute` / `stitched` из `BlendAnalysisStore.swift`:
// откуда берётся звук (свой файл, прямая ссылка, HLS SoundCloud склейкой), офлайн — без запросов, пределы, ошибки с теми
// же именами. Декод (`MediaCodec`) и расчёт подменены: проверяется маршрут и файлы, а не сигнал.

class BlendAnalysisStoreTest {
    private lateinit var root: File
    private lateinit var server: MockWebServer
    private val routes = HashMap<String, MockResponse>()
    private val requested = java.util.Collections.synchronizedList(ArrayList<String>())

    private var offline = false
    @Volatile private var mayDownload = true
    private var tracks = HashMap<String, Track>()
    private val decoded = ArrayList<File>()
    private val decodedBytes = ArrayList<String>()
    private var streamOf: (Track) -> StreamSource = { StreamSource.File(url("/direct.mp3"), "MP3 128") }
    private var downloadOf: (String) -> DownloadSource = { DownloadSource(url("/p.m3u8"), "mp3", "AAC 160", isHls = true) }
    private var localOf: (String) -> File? = { null }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("blend-store-test").toFile()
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
        route("/direct.mp3", "ID3-direct")
        route("/p.m3u8", "#EXTM3U\n#EXTINF:10,\ns0.mp3\n#EXTINF:10,\ns1.mp3\n#EXT-X-ENDLIST\n")
        route("/s0.mp3", "ID3-AAA")
        route("/s1.mp3", "-BBB")
    }

    @After
    fun tearDown() {
        server.close()
        root.deleteRecursively()
    }

    private fun url(path: String) = server.url(path).toString()

    private fun route(path: String, body: String) {
        routes[path] = MockResponse.Builder().body(body).build()
    }

    private fun track(ref: String, durationMs: Int = 200_000): Track =
        Track(ref = ref, title = ref, artist = "a", durationMs = durationMs).also { tracks[ref] = it }

    private val stitches get() = BlendStitchCache(File(root, "stitch"))

    private fun store(): BlendAnalysisStore =
        BlendAnalysisStore(
            directory = File(root, "analysis"),
            stitches = stitches,
            tempDirectory = File(root, "tmp"),
            sources = BlendAnalysisSources(
                localFile = { localOf(it) },
                stream = { streamOf(it) },
                downloadSource = { downloadOf(it) },
                files = HttpFileDownloader(),
            ),
            trackOf = { tracks[it] },
            decoder = { file ->
                decoded.add(file)
                decodedBytes.add(file.readText())
                FloatArray(64) { 0.1f }
            },
            analyzer = { _, ref -> BlendFixtures.an(ref, -10.0) },
            isOffline = { offline },
            mayDownload = { mayDownload },
            io = Dispatchers.Unconfined,
            cpu = Dispatchers.Unconfined,
        )

    private fun errorOf(block: suspend () -> Unit): BlendAnalysisError =
        runBlocking { assertFailsWith<BlendAnalysisException> { block() }.error }

    @Test
    fun byteLimitCoversHlsPartsTogetherAndRejectsBeforeWritingPastTheLimit() = runBlocking<Unit> {
        val file = File(root, "test-hls.mp3")
        val sizes = mutableListOf<Long>()
        val files = HttpFileDownloader().checkingBytes {
            sizes.add(it)
            if (it > 10) throw BlendAnalysisException(BlendAnalysisError.TOO_BIG)
        }
        assertEquals(BlendAnalysisError.TOO_BIG, errorOf { files.fetchHls(url("/p.m3u8"), file) })
        assertTrue(sizes.last() > 10)
        assertTrue(!file.exists())
    }

    @Test
    fun mobileNetworkDoesNotResolveStreamsOrPreventLocalAnalysis() = runBlocking<Unit> {
        val track = track("sc:cell")
        var lookedUp = 0
        streamOf = { lookedUp++; StreamSource.File(url("/direct.mp3"), "MP3 128") }
        mayDownload = false
        val storage = store()
        assertEquals(BlendAnalysisError.OFFLINE, errorOf { storage.deps.compute(track.ref) })
        storage.prefetchStitch(track)
        assertEquals(0, lookedUp)
        assertTrue(requested.isEmpty())
        localOf = { File(root, "mine").apply { writeText("local") } }
        assertEquals(track.ref, storage.deps.compute(track.ref).ref)
        assertEquals(listOf("local"), decodedBytes)
    }

    @Test
    fun wifiLossAbortsAnOpenConnectionAndErasesTheTemporaryFile() = runBlocking<Unit> {
        val ref = track("sc:wifi").ref
        routes["/direct.mp3"] = MockResponse.Builder().body("delayed")
            .bodyDelay(1400, TimeUnit.MILLISECONDS).build()
        val storage = store()
        val result = async(Dispatchers.IO) {
            runCatching { storage.deps.compute(ref) }.exceptionOrNull() as? BlendAnalysisException
        }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        mayDownload = false
        storage.networkChanged()
        assertEquals(BlendAnalysisError.OFFLINE, withTimeoutOrNull(900) { result.await()?.error })
        assertTrue(decoded.isEmpty())
        assertTrue(File(root, "tmp").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun ownFileIsAnalyzedWithoutAnyRequest() = runBlocking<Unit> {
        val file = File(root, "mine.mp3").apply { writeText("own") }
        localOf = { file }
        track("ym:1")

        val result = store().deps.compute("ym:1")

        assertEquals("ym:1", result.ref)
        assertEquals(listOf(file), decoded)
        assertTrue(requested.isEmpty())
    }

    @Test
    fun ownFileIsAnalyzedEvenOfflineAndEvenWhenLong() = runBlocking<Unit> {
        val file = File(root, "mine.mp3").apply { writeText("own") }
        localOf = { file }
        track("ym:1", durationMs = BlendAnalysisFiles.MAX_DURATION_MS + 1)
        offline = true

        assertNotNull(store().deps.compute("ym:1"))
    }

    @Test
    fun stitchedFileInCacheIsUsedBeforeNetwork() = runBlocking<Unit> {
        track("sc:1")
        val cached = stitches.put("sc:1", File(root, "src.mp3").apply { writeText("cached") })

        store().deps.compute("sc:1")

        assertEquals(listOf(cached.name), decoded.map { it.name })
        assertTrue(requested.isEmpty())
    }

    @Test
    fun unknownTrackFailsWithNoTrack() {
        assertEquals(BlendAnalysisError.NO_TRACK, errorOf { store().deps.compute("sc:404") })
    }

    @Test
    fun offlineWithoutFileFailsBeforeAnyRequest() {
        track("ym:1")
        offline = true
        assertEquals(BlendAnalysisError.OFFLINE, errorOf { store().deps.compute("ym:1") })
        assertTrue(requested.isEmpty())
    }

    @Test
    fun tooLongTrackIsSkippedWithoutRequest() {
        track("ym:1", durationMs = BlendAnalysisFiles.MAX_DURATION_MS + 1)
        assertEquals(BlendAnalysisError.TOO_LONG, errorOf { store().deps.compute("ym:1") })
        assertTrue(requested.isEmpty())
    }

    @Test
    fun directLinkIsDownloadedAnalyzedAndTempRemoved() = runBlocking<Unit> {
        track("ym:1")

        store().deps.compute("ym:1")

        assertEquals(listOf("/direct.mp3"), requested)
        assertEquals(listOf("ID3-direct"), decodedBytes)
        assertTrue(File(root, "tmp").listFiles().orEmpty().isEmpty(), "временный файл стёрт")
        assertTrue(stitches.entries().isEmpty(), "прямой файл в кэш склеенных не идёт")
    }

    @Test
    fun hlsSoundCloudIsStitchedAnalyzedAndKept() = runBlocking<Unit> {
        track("sc:1")
        streamOf = { StreamSource.Hls(url("/p.m3u8"), "AAC 160") }

        store().deps.compute("sc:1")

        assertEquals(listOf("ID3-AAA-BBB"), decodedBytes)
        val kept = stitches.localFile("sc:1")
        assertNotNull(kept, "склеенный файл остался для дека")
        assertEquals("ID3-AAA-BBB", kept.readText())
        assertTrue(File(root, "tmp").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun hlsOfOtherServiceIsUnsupported() {
        track("yt:abc")
        streamOf = { StreamSource.Hls(url("/p.m3u8"), "HLS") }
        assertEquals(BlendAnalysisError.HLS, errorOf { store().deps.compute("yt:abc") })
        assertTrue(requested.isEmpty())
    }

    @Test
    fun badStatusFailsAndLeavesNoTempFile() {
        track("ym:1")
        streamOf = { StreamSource.File(url("/missing.mp3"), "MP3") }
        assertFailsWith<com.folzy.sonar.core.net.HttpStatus> { runBlocking { store().deps.compute("ym:1") } }
        assertTrue(File(root, "tmp").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun offlineSwitchedOnDuringStitchDropsTheFile() {
        track("sc:1")
        streamOf = { StreamSource.Hls(url("/p.m3u8"), "AAC 160") }
        downloadOf = {
            offline = true
            DownloadSource(url("/p.m3u8"), "mp3", "AAC 160", isHls = true)
        }
        // офлайн включили, пока шла склейка: ошибка `offline`, ни временного, ни склеенного файла не остаётся
        assertEquals(BlendAnalysisError.OFFLINE, errorOf { store().deps.compute("sc:1") })
        assertTrue(File(root, "tmp").listFiles().orEmpty().isEmpty())
        assertNull(stitches.localFile("sc:1"))
    }

    @Test
    fun emptyDecodeIsDecodeError() {
        track("ym:1")
        val empty = BlendAnalysisStore(
            directory = File(root, "analysis"), stitches = stitches, tempDirectory = File(root, "tmp"),
            sources = BlendAnalysisSources({ null }, { StreamSource.File(url("/direct.mp3"), "MP3") }, { error("нет") }, HttpFileDownloader()),
            trackOf = { tracks[it] }, decoder = { FloatArray(0) }, isOffline = { false },
            io = Dispatchers.Unconfined, cpu = Dispatchers.Unconfined,
        )
        assertEquals(BlendAnalysisError.DECODE, errorOf { empty.deps.compute("ym:1") })
    }

    @Test
    fun savedAnalysisIsLoadedBack() = runBlocking<Unit> {
        val store = store()
        val analysis: BlendAnalysis = BlendFixtures.an("sc:5", -9.0)

        store.deps.save(analysis)
        val loaded = store.deps.load(listOf("sc:5", "sc:6"))

        assertEquals(mapOf("sc:5" to analysis), loaded)
        assertEquals(BLEND_ANALYSIS_VERSION, loaded.getValue("sc:5").version)
    }

    @Test
    fun clearErasesAnalysesAndStitches() = runBlocking<Unit> {
        val store = store()
        store.deps.save(BlendFixtures.an("sc:5", -9.0))
        stitches.put("sc:5", File(root, "x.mp3").apply { writeText("x") })
        assertTrue(store.hasFile("sc:5"))

        store.clear()

        assertTrue(store.deps.load(listOf("sc:5")).isEmpty())
        assertTrue(!store.hasFile("sc:5"))
    }

    @Test
    fun prefetchStitchOnlyForHls() = runBlocking<Unit> {
        val sc = track("sc:1")
        streamOf = { StreamSource.Hls(url("/p.m3u8"), "AAC 160") }
        store().prefetchStitch(sc)
        assertNotNull(stitches.localFile("sc:1"))

        val ym = track("ym:2")
        streamOf = { StreamSource.File(url("/direct.mp3"), "MP3") }
        store().prefetchStitch(ym)
        assertNull(stitches.localFile("ym:2"))
    }

    @Test
    fun prefetchStitchSwallowsFailures() = runBlocking<Unit> {
        val sc = track("sc:1")
        streamOf = { throw java.io.IOException("нет ссылки") }
        store().prefetchStitch(sc)
        streamOf = { StreamSource.Hls(url("/p.m3u8"), "AAC 160") }
        downloadOf = { DownloadSource(url("/nope.m3u8"), "mp3", "AAC 160", isHls = true) }
        store().prefetchStitch(sc)
        assertNull(stitches.localFile("sc:1"))
    }

    @Test
    fun cleanTempRemovesOnlyOldLeftovers() {
        val tmp = File(root, "tmp").apply { mkdirs() }
        val old = File(tmp, "blend-old.mp3").apply { writeText("x"); setLastModified(1_000L) }
        val fresh = File(tmp, "blend-new.mp3").apply { writeText("y"); setLastModified(9_000L) }

        store().cleanTemp(olderThanMs = 5_000L)

        assertTrue(!old.exists(), "хвост прошлого запуска стирается")
        assertTrue(fresh.exists(), "файл текущего анализа не трогаем")
        store().cleanTemp(olderThanMs = 5_000L) // нет папки/пусто — не падает
        File(root, "tmp").deleteRecursively()
        store().cleanTemp(olderThanMs = 5_000L)
    }
}
