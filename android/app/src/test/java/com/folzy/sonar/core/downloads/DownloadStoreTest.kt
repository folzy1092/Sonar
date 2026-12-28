package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.HttpStatus
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Очередь «Скачать» с фальшивым загрузчиком (`docs/OFFLINE.md` §8.3) — порт `DownloadPlanTests.swift`. */
class DownloadStoreTest {
    private lateinit var directory: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("downloads-test").toFile().resolve("Downloads")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        directory.parentFile?.deleteRecursively()
    }

    private fun track(ref: String, cover: String? = null, title: String = ref) =
        Track(ref = ref, title = title, artist = "a", durationMs = 1000, coverUrl = cover)

    private fun store(
        fetcher: DownloadFetcher,
        mayStart: () -> Boolean = { true },
        isOffline: () -> Boolean = { false },
        fetchesCovers: Boolean = true,
        dir: File = directory,
    ) = DownloadStore(fetcher, dir, scope, mayStart, isOffline, Dispatchers.IO, fetchesCovers).also { it.load() }

    private fun poll(condition: () -> Boolean) = runBlocking {
        repeat(500) {
            if (condition()) return@runBlocking
            delay(10)
        }
        throw AssertionError("не дождались")
    }

    private fun settle() = runBlocking { delay(80) }

    /** Скачивает `body`; считает вызовы и держит загрузки, пока `gate` закрыт. */
    private class FakeFetcher(
        var body: ByteArray = "ID3".toByteArray(),
        var gated: Boolean = false,
        var failure: Exception? = null,
        var extension: String = "mp3",
    ) : DownloadFetcher {
        var onFile: ((String) -> Unit)? = null
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val requested = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val entered = AtomicInteger()
        val aborted = AtomicInteger()
        val sources = AtomicInteger()
        val coverFetches = AtomicInteger()

        @Volatile
        var open = !gated

        /** Закрыт — обложка «качается» и ждёт. */
        @Volatile
        var coverOpen = true

        /** Столько первых загрузок обложки падают. */
        val coverFailures = AtomicInteger()

        override suspend fun source(track: Track): DownloadSource {
            requested.add(track.ref)
            sources.incrementAndGet()
            return DownloadSource("https://example.com/${track.ref}", extension, "MP3 320")
        }

        override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) {
            if (url.endsWith(".jpg")) {
                coverFetches.incrementAndGet()
                while (!coverOpen) delay(5)
                if (coverFailures.getAndUpdate { maxOf(0, it - 1) } > 0) throw IOException("обложка не скачалась")
                destination.writeBytes(byteArrayOf(1, 2, 3))
                return
            }
            entered.incrementAndGet()
            peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                while (!open) delay(5)
                onFile?.invoke(url.substringAfterLast('/'))
                failure?.let { throw it }
            } catch (cancel: CancellationException) {
                aborted.incrementAndGet()
                throw cancel
            } finally {
                running.decrementAndGet()
            }
            progress(1.0)
            destination.writeBytes(body)
        }
    }

    @Test
    fun fullTestVolumeKeepsCompletedDownload() {
        val volume = System.getenv("SONAR_LIMITED_TEST_VOLUME")
        org.junit.Assume.assumeTrue("Нужен отдельный тестовый том менее 32 МБ", volume != null)
        val root = File(checkNotNull(volume))
        check(root.usableSpace in 1L until 32L * 1024 * 1024)
        val folder = Files.createTempDirectory(root.toPath(), "android-downloads").toFile()
        try {
            val fetcher = FakeFetcher()
            val first = store(fetcher, dir = folder)
            first.download(track("sc:1"))
            poll { first.isDownloaded("sc:1") }
            fetcher.body = ByteArray(32 * 1024 * 1024) { 1 }
            first.download(track("sc:2"))
            poll { first.isFailed("sc:2") }
            assertFalse(first.isDownloaded("sc:2"))
            assertFalse(folder.listFiles().orEmpty().any { it.extension == "part" })
            val cold = store(FakeFetcher(), dir = folder)
            assertEquals("ID3", cold.localFile("sc:1")?.readText())
            assertNull(cold.localFile("sc:2"))
        } finally {
            folder.deleteRecursively()
        }
    }

    /** Дочерняя JVM останавливается до переноса .part или после переноса, пока индекс прежний. */
    object RestartChild {
        @JvmStatic
        fun main(args: Array<String>) {
            val holder = DownloadStoreTest()
            holder.directory = File(args[0])
            holder.scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val target = holder.store(FakeFetcher())
            val part = holder.directory.resolve("incoming.part")
            part.writeText("ID3new")
            fun waitForParent() {
                holder.directory.resolve("ready").writeText(args[1])
                Thread.sleep(30000)
                error("Родитель не остановил тестовую JVM")
            }
            if (args[1] == "before") waitForParent()
            target.beforeCommit = { waitForParent() }
            runBlocking { target.adopt(holder.track("sc:2"), part, quality = "MP3") }
        }
    }

    @Test
    fun forcedExitAroundMoveKeepsPreviousIndex() {
        val classpath = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<java.net.URLClassLoader>().flatMap { it.getURLs().asSequence() }
            .filter { it.protocol == "file" }.map { File(it.toURI()).path }
            .plus(System.getProperty("java.class.path")).distinct().joinToString(File.pathSeparator)
        val first = store(FakeFetcher())
        first.download(track("sc:1"))
        poll { first.isDownloaded("sc:1") }
        val marker = directory.resolve("ready")
        for (stage in listOf("before", "after")) {
            marker.delete()
            val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
                "-cp", classpath, RestartChild::class.java.name, directory.path, stage)
                .redirectErrorStream(true).redirectOutput(directory.resolve("worker.log")).start()
            try {
                poll { !process.isAlive || (marker.exists() && marker.readText() == stage) }
                assertTrue(process.isAlive, directory.resolve("worker.log").readText())
                assertEquals(stage == "before", directory.resolve("incoming.part").exists())
            } finally {
                process.destroyForcibly().waitFor()
            }
            val cold = store(FakeFetcher())
            assertEquals("ID3", cold.localFile("sc:1")?.readText())
            assertNull(cold.localFile("sc:2"))
            assertFalse(directory.resolve("incoming.part").exists())
        }
    }

    @Test
    fun downloadsTrackToFileAndPersistsNewestFirst() {
        val fetcher = FakeFetcher()
        val first = store(fetcher)
        first.download(track("sc:1").copy(releaseYear = 2018))
        poll { first.isDownloaded("sc:1") }
        first.download(track("sc:2"))
        poll { first.isDownloaded("sc:2") }

        assertEquals(listOf("sc:2", "sc:1"), first.downloaded.value.map { it.ref })
        assertEquals("sc_1.mp3", first.localFile("sc:1")?.name)
        assertEquals("MP3 320", first.quality("sc:1"))
        assertEquals(6, first.totalBytes)
        assertTrue(first.states.value.isEmpty())
        assertEquals(0, directory.listFiles { f -> f.extension == "part" }!!.size)

        val reloaded = store(FakeFetcher())
        assertEquals(listOf("sc:2", "sc:1"), reloaded.downloaded.value.map { it.ref })
        assertNotNull(reloaded.localFile("sc:1"))
        assertEquals(listOf(null, 2018), reloaded.downloaded.value.map { it.releaseYear })
    }

    @Test
    fun offlineSetCannotCountAFileThatWasTruncatedAfterIndexing() {
        val source = store(FakeFetcher())
        source.download(track("sc:1"))
        poll { source.isDownloaded("sc:1") }
        val file = assertNotNull(source.localFile("sc:1"))
        file.writeText("ID")
        assertNull(source.localFile("sc:1"))
        file.writeBytes(byteArrayOf())
        assertNull(source.localFile("sc:1"))
        file.delete()
        file.mkdir()
        assertNull(source.localFile("sc:1"))
    }

    @Test
    fun emptyAudioNeverBecomesReady() {
        val store = store(FakeFetcher(body = byteArrayOf()))
        store.download(track("sc:1"))
        poll { !store.isQueued("sc:1") }
        assertFalse(store.isDownloaded("sc:1"))
        assertTrue(store.isFailed("sc:1"))
        assertTrue(store(FakeFetcher()).downloaded.value.isEmpty())
    }

    @Test
    fun failedIndexWriteKeepsExistingCopyAndDropsCandidate() {
        val store = store(FakeFetcher())
        store.download(track("sc:1"))
        poll { store.isDownloaded("sc:1") }
        val first = assertNotNull(store.localFile("sc:1")).readBytes()
        // Системный отказ записи временного индекса без заполнения диска.
        val blocked = File(directory, DownloadStore.INDEX_NAME + ".tmp")
        assertTrue(blocked.mkdir())
        store.download(track("sc:2"))
        poll { !store.isQueued("sc:2") }
        assertFalse(store.isDownloaded("sc:2"))
        assertFalse(File(directory, "sc_2.mp3").exists())
        assertTrue(store.isFailed("sc:2"))
        assertEquals("Не удалось обновить список загрузок", assertIs<DownloadState.Failed>(store.state("sc:2")).reason)
        assertTrue(first.contentEquals(store(FakeFetcher()).localFile("sc:1")!!.readBytes()))
    }

    @Test
    fun truncatedAudioIsNotRestoredFromIndex() {
        val original = store(FakeFetcher())
        original.download(track("sc:1"))
        poll { original.isDownloaded("sc:1") }
        original.localFile("sc:1")!!.writeText("I")
        assertFalse(store(FakeFetcher()).isDownloaded("sc:1"))
    }

    @Test
    fun recoverDownloadIndexFromDirectory() {
        assertTrue(directory.mkdirs())
        // SONAR_LARGE_STORE=1 — отдельный прогон с 50 тысячами файлов.
        val count = if (System.getenv("SONAR_LARGE_STORE") == "1") 50_000 else 50
        val entries = List(count) { i ->
            val file = File(directory, "sc_$i.mp3")
            file.writeText("ID3")
            DownloadStore.Entry(track("sc:$i"), file.name, "mp3", 3)
        }
        File(directory, DownloadStore.INDEX_NAME).writeText(com.folzy.sonar.core.model.SonarJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(DownloadStore.Entry.serializer()), entries))
        val partial = File(directory, "unfinished.part")
        partial.writeText("x")
        val start = System.nanoTime()
        val initial = store(FakeFetcher())
        assertEquals(count, initial.downloaded.value.size)
        assertFalse(partial.exists())
        println("O08 records=$count elapsedMs=" + (System.nanoTime() - start) / 1_000_000)
        File(directory, "sc_8.mp3").delete()
        File(directory, "sc_9.mp3").writeText("I")
        val restored = store(FakeFetcher())
        assertEquals(count - 2, restored.downloaded.value.size)
        assertNotNull(restored.localFile("sc:${count - 1}"))
        assertFalse(restored.isDownloaded("sc:8"))
        assertFalse(restored.isDownloaded("sc:9"))
    }

    @Test
    fun missingFileDropsTrackOnReload() {
        val first = store(FakeFetcher())
        first.download(track("sc:1"))
        poll { first.isDownloaded("sc:1") }
        first.localFile("sc:1")!!.delete()
        val reloaded = store(FakeFetcher())
        assertFalse(reloaded.isDownloaded("sc:1"))
        assertTrue(reloaded.downloaded.value.isEmpty())
    }

    @Test
    fun extensionComesFromContent() {
        val fetcher = FakeFetcher(body = "fLaC....".toByteArray(), extension = "mp3")
        val store = store(fetcher)
        store.download(track("ym:1"))
        poll { store.isDownloaded("ym:1") }
        assertEquals("ym_1.flac", store.localFile("ym:1")?.name)
    }

    @Test
    fun playbackStallYieldsBothTransfersAndResumesOnlyRequestedNext() {
        val fetcher = FakeFetcher(gated = true)
        val store = store(fetcher)
        store.download(listOf(track("sc:1"), track("sc:2"), track("sc:3")))
        poll { fetcher.running.get() == 2 }
        store.audioWaiting(true)
        poll { fetcher.aborted.get() == 2 }
        store.schedule(true, "sc:3")
        store.resume()
        assertEquals(2, fetcher.entered.get())
        assertTrue(store.downloaded.value.isEmpty())
        store.audioWaiting(false)
        poll { fetcher.entered.get() == 3 }
        assertEquals("sc:3", fetcher.requested.last())
        assertEquals(1, fetcher.running.get())
        fetcher.open = true
        poll { store.downloaded.value.size == 3 }
        assertEquals(5, fetcher.entered.get())
    }

    @Test
    fun manualPauseSurvivesNetworkAndPlaybackRecoveryUntilExplicitResume() {
        val fetcher = FakeFetcher(gated = true)
        val store = store(fetcher)
        store.schedule(true, "sc:3")
        store.download((1..3).map { track("sc:$it") })
        poll { fetcher.running.get() == 1 }
        assertEquals(listOf("sc:3"), fetcher.requested.toList())
        store.pauseByUser(true)
        poll { fetcher.aborted.get() == 1 && store.states.value.values.all { it == DownloadState.Queued } }
        store.audioWaiting(true)
        store.resume()
        store.schedule(true, "sc:2")
        store.audioWaiting(false)
        store.resume()
        settle()
        assertTrue(store.paused.value)
        assertEquals(1, fetcher.entered.get())
        store.pauseByUser(false)
        poll { fetcher.entered.get() == 2 }
        assertEquals("sc:2", fetcher.requested.last())
        fetcher.open = true
        poll { store.downloaded.value.size == 3 }
        assertEquals(1, fetcher.peak.get())
        assertFalse(store.paused.value)
    }

    @Test
    fun constrainedWaveAndManualStoresShareOneSlotEvenWhenCancelledBeforeAcquisition() {
        val fetcher = FakeFetcher(gated = true)
        val slot = DownloadSlots()
        fun limited(dir: File) = DownloadStore(fetcher, dir, scope, isOffline = { false }, limitedSlot = slot)
            .apply { load(); schedule(true, null) }
        val store = limited(directory)
        val wave = limited(File(directory.parentFile, "wave"))
        store.download(track("sc:manual"))
        poll { fetcher.running.get() == 1 }
        wave.download(track("sc:next"))
        settle()
        assertEquals(1, fetcher.entered.get())
        assertEquals(DownloadState.Queued, wave.state("sc:next"))
        wave.audioWaiting(true)
        store.pauseByUser(true)
        poll { fetcher.running.get() == 0 }
        wave.audioWaiting(false)
        poll { fetcher.running.get() == 1 }
        assertEquals("sc:next", fetcher.requested.last())
        store.pauseByUser(false)
        fetcher.open = true
        poll { wave.isDownloaded("sc:next") && store.isDownloaded("sc:manual") }
        assertEquals(1, fetcher.peak.get())
        assertEquals(1, fetcher.requested.count { it == "sc:next" })
    }

    @Test
    fun pendingPauseDoesNotMoveToAnotherUser() {
        val fetcher = FakeFetcher(gated = true)
        val user = AtomicInteger(1)
        val store = DownloadStore(fetcher, directory, scope, isOffline = { false }, owner = { user.get().toLong() })
        store.load()
        store.download(track("sc:1"))
        poll { fetcher.running.get() == 1 }
        store.pauseByUser(true)
        poll { fetcher.running.get() == 0 }
        user.incrementAndGet()
        store.accountChanged()
        assertFalse(store.paused.value)
        assertTrue(store.states.value.isEmpty())
        fetcher.open = true
        store.download(track("sc:2"))
        poll { store.isDownloaded("sc:2") }
        assertFalse(store.isDownloaded("sc:1"))
    }

    @Test
    fun constrainedQueueSelectsOnlyRequestedNextAndRestoresSlots() {
        val fetcher = FakeFetcher(gated = true)
        val allowed = java.util.concurrent.atomic.AtomicBoolean(false)
        val store = store(fetcher, mayStart = allowed::get)
        store.schedule(true, "sc:4")
        store.download(listOf(track("sc:1"), track("sc:2"), track("sc:3")))
        allowed.set(true)
        store.schedule(true, "sc:3")
        poll { fetcher.entered.get() == 1 }
        assertEquals(listOf("sc:3"), fetcher.requested.toList())
        assertFalse(store.isQueued("sc:4"))
        store.schedule(true, "sc:1")
        assertEquals(1, fetcher.entered.get())
        store.schedule(false, "sc:1")
        poll { fetcher.entered.get() == 2 }
        fetcher.open = true
        poll { store.downloaded.value.size == 3 }
        assertEquals(3, fetcher.sources.get())
        assertEquals(2, fetcher.peak.get())
    }

    @Test
    fun reviewedBatchRepairsTruncatedAudioAndDoesNotDuplicateValidTracks() {
        val fetcher = FakeFetcher()
        val store = store(fetcher)
        val songs = listOf(track("sc:1"), track("sc:2"))
        store.download(songs)
        poll { store.downloaded.value.size == 2 && store.states.value.isEmpty() }
        store.localFile("sc:1")!!.writeText("I")
        settle()
        assertEquals(1, store.enqueueReviewed(songs + songs))
        store.resume()
        poll { store.localFile("sc:1")?.length() == 3L }
        assertEquals(3, fetcher.sources.get())
        assertEquals(2, store.downloaded.value.size)
    }

    @Test
    fun manualRetryRestoresVanishedFileOnce() {
        val fetcher = FakeFetcher()
        val store = store(fetcher)
        val song = track("sc:22")
        store.download(song)
        poll { store.localFile(song.ref) != null && store.states.value.isEmpty() }
        assertTrue(store.localFile(song.ref)!!.delete())
        repeat(2) { store.download(song) }
        poll { store.localFile(song.ref) != null && store.states.value.isEmpty() }
        assertEquals(2, fetcher.sources.get())
        assertEquals(1, store.downloaded.value.size)
    }

    @Test
    fun queueRunsTwoAtATime() {
        val fetcher = FakeFetcher(gated = true)
        val store = store(fetcher)
        val refs = listOf("sc:1", "sc:2", "sc:3")
        refs.forEach { store.download(track(it)) }
        assertEquals(3, store.states.value.size, "третий ждёт в очереди")
        poll { fetcher.running.get() == 2 }
        settle()
        assertEquals(DownloadPlan.PARALLEL, fetcher.peak.get())
        assertEquals(1, store.states.value.values.count { it == DownloadState.Queued })

        fetcher.open = true
        poll { refs.all(store::isDownloaded) }
        assertEquals(DownloadPlan.PARALLEL, fetcher.peak.get())
        assertTrue(store.states.value.isEmpty())
    }

    @Test
    fun downloadingTwiceDoesNotDuplicate() {
        val fetcher = FakeFetcher(gated = true)
        val store = store(fetcher)
        store.download(track("sc:1"))
        store.download(track("sc:1"))
        poll { fetcher.running.get() == 1 }
        settle()
        assertEquals(1, fetcher.entered.get())
        fetcher.open = true
        poll { store.isDownloaded("sc:1") }
        store.download(track("sc:1"))
        settle()
        assertEquals(1, fetcher.entered.get(), "скачанный повторно не качается")
    }

    /** «Удалить» рвёт идущую загрузку, а снова «Скачать» начинает её заново — не параллельно. */
    @Test
    fun redownloadWhileCancelledRestartsAfterAbort() {
        val fetcher = FakeFetcher(gated = true)
        val store = store(fetcher)
        store.download(track("sc:1"))
        poll { fetcher.running.get() == 1 }
        store.remove("sc:1")
        assertNull(store.state("sc:1"))
        store.download(track("sc:1"))
        assertTrue(store.isQueued("sc:1"))
        poll { fetcher.aborted.get() == 1 }
        poll { fetcher.entered.get() == 2 }
        assertEquals(1, fetcher.peak.get(), "двух загрузок того же трека сразу нет")

        fetcher.open = true
        poll { store.isDownloaded("sc:1") }
    }

    @Test
    fun removeAbortsRunningFetchWithoutError() {
        val fetcher = FakeFetcher(gated = true)
        val store = store(fetcher)
        store.download(track("sc:1"))
        poll { fetcher.running.get() == 1 }
        store.remove("sc:1")
        poll { fetcher.aborted.get() == 1 }
        settle()
        assertNull(store.state("sc:1"))
        assertFalse(store.isDownloaded("sc:1"))
        assertNull(store.message.value, "отмена — не ошибка")
    }

    @Test
    fun sharedCoversReadOncePerIndexLoadEvenWhenMissing() {
        val folder = File(directory, DownloadStore.COVERS_DIR).apply { mkdirs() }
        val albums = List(6) { DownloadStore.coverName("https://covers.invalid/studio-$it.jpg") }
        val rows = List(2000) { albums[(it % 48) / 8] }
        albums.forEach { File(folder, it).writeText("cover") }
        var probes = 0
        fun exists(name: String) = File(folder, name).exists().also { probes++ }
        val before = rows.filter(::exists).toSet()
        assertEquals(2000, probes)
        probes = 0
        assertEquals(before, DownloadStore.existingCovers(rows.asSequence(), ::exists))
        assertEquals(6, probes)

        val lost = File(folder, albums.first())
        assertTrue(lost.delete())
        probes = 0
        assertEquals(before - albums.first(), DownloadStore.existingCovers(rows.asSequence(), ::exists))
        assertEquals(6, probes)
        lost.writeText("restored")
        probes = 0
        assertEquals(before, DownloadStore.existingCovers(rows.asSequence(), ::exists))
        assertEquals(6, probes)
    }

    @Test
    fun coversCanBeOff() {
        val store = store(FakeFetcher(), fetchesCovers = false)
        store.download(track("sc:1", cover = "https://example.com/cover.jpg"))
        poll { store.isDownloaded("sc:1") }
        settle()
        assertNull(store.localCover("https://example.com/cover.jpg"))
    }

    @Test
    fun knownCoverAnswersFromMemoryWithoutTouchingDisk() {
        val store = store(FakeFetcher())
        val cover = "https://example.com/known.jpg"
        assertNull(store.knownCover(cover))
        store.download(track("sc:1", cover = cover))
        poll { store.localCover(cover) != null }
        val file = store.knownCover(cover)!!
        file.delete()
        assertNotNull(store.knownCover(cover), "по памяти: файл мог пропасть, но обложка числится")
        assertNull(store.localCover(cover), "localCover сверяется с диском")
    }

    @Test
    fun oneCoverPerAlbumSurvivesUntilLastTrackGone() {
        val fetcher = FakeFetcher()
        val store = store(fetcher)
        val cover = "https://i1.sndcdn.com/artworks-a-t500x500.jpg"
        store.download(track("sc:1", cover = cover))
        poll { store.localCover(cover) != null }
        store.download(track("sc:2", cover = "https://i1.sndcdn.com/artworks-a-large.jpg"))
        poll { store.isDownloaded("sc:2") }
        settle()
        assertEquals(1, fetcher.coverFetches.get(), "одна обложка на альбом")
        val file = store.localCover(cover)!!
        assertTrue(file.exists())

        store.remove("sc:1")
        assertTrue(file.exists(), "обложка нужна второму треку")
        store.remove("sc:2")
        assertNull(store.localCover(cover))
        poll { !file.exists() }
    }

    @Test
    fun queueWaitsForWifiWithoutError() {
        var wifi = false
        val fetcher = FakeFetcher()
        val store = store(fetcher, mayStart = { wifi })
        store.download(track("sc:1"))
        settle()
        assertEquals(DownloadState.Queued, store.state("sc:1"), "ждёт Wi-Fi в очереди")
        assertFalse(store.isDownloaded("sc:1"))
        assertNull(store.message.value, "ожидание — не ошибка")
        assertEquals(0, fetcher.sources.get())

        wifi = true
        store.resume()
        poll { store.isDownloaded("sc:1") }
        assertNull(store.message.value)
    }

    @Test
    fun offlineHoldsQueueAndRefusesNewDownloads() {
        var offline = false
        val fetcher = FakeFetcher()
        val store = store(fetcher, isOffline = { offline })
        offline = true
        store.download(track("sc:1"))
        assertFalse(store.isQueued("sc:1"))
        assertNotNull(store.message.value)
        store.consumeMessage()
        assertNull(store.message.value)

        offline = false
        store.download(track("sc:1"))
        poll { store.isDownloaded("sc:1") }
    }

    @Test
    fun interruptAllPutsRunningTracksBackFirstAndResumeFinishesThem() {
        var offline = false
        val fetcher = FakeFetcher(gated = true)
        val store = store(fetcher, isOffline = { offline })
        store.download(track("sc:1"))
        store.download(track("sc:2"))
        poll { fetcher.running.get() == 2 }
        offline = true
        store.interruptAll()
        poll { fetcher.running.get() == 0 }
        settle()
        assertEquals(DownloadState.Queued, store.state("sc:1"))
        assertEquals(DownloadState.Queued, store.state("sc:2"))
        assertNull(store.message.value, "обрыв из-за офлайна — не ошибка")

        offline = false
        fetcher.open = true
        store.resume()
        poll { store.isDownloaded("sc:1") && store.isDownloaded("sc:2") }
    }

    @Test
    fun networkDropMidDownloadWaitsInsteadOfFailing() {
        var wifi = true
        val fetcher = FakeFetcher(gated = true, failure = IOException("обрыв"))
        val store = store(fetcher, mayStart = { wifi })
        store.download(track("sc:1"))
        poll { fetcher.running.get() == 1 }
        wifi = false
        fetcher.open = true
        poll { fetcher.entered.get() >= 1 && fetcher.running.get() == 0 }
        settle()
        assertEquals(DownloadState.Queued, store.state("sc:1"))
        assertNull(store.message.value)

        wifi = true
        fetcher.failure = null
        store.resume()
        poll { store.isDownloaded("sc:1") }
    }

    @Test
    fun cannotDownloadFailsOnceWithoutRetries() {
        val fetcher = FakeFetcher(failure = ServiceError(CANNOT_DOWNLOAD))
        val store = store(fetcher)
        store.download(track("sc:1", title = "Песня"))
        poll { store.state("sc:1") is DownloadState.Failed }
        settle()
        assertIs<DownloadState.Failed>(store.state("sc:1"))
        assertEquals(1, fetcher.sources.get(), "без повторов")
        assertTrue(store.message.value!!.contains("Песня"))
        assertFalse(store.isQueued("sc:1"))
        assertEquals(0, directory.listFiles { f -> f.extension == "part" }!!.size)

        // новая попытка сбрасывает ошибку
        fetcher.failure = null
        store.download(track("sc:1", title = "Песня"))
        poll { store.isDownloaded("sc:1") }
        assertNull(store.state("sc:1"))
    }

    @Test
    fun removeDeletesFileAndNotifiesHooks() {
        val store = store(FakeFetcher())
        val saved = mutableListOf<String>()
        val removed = mutableListOf<String>()
        store.onSaved = { saved.add(it.ref) }
        store.onRemoved = { removed.add(it) }
        store.download(track("sc:1"))
        poll { store.isDownloaded("sc:1") && saved.isNotEmpty() }
        val file = store.localFile("sc:1")!!

        store.remove("sc:1")
        assertFalse(store.isDownloaded("sc:1"), "в памяти — сразу")
        assertEquals(listOf("sc:1"), saved)
        assertEquals(listOf("sc:1"), removed)
        poll { !file.exists() }
        poll { store(FakeFetcher()).downloaded.value.isEmpty() }
    }

    @Test
    fun removeAllClearsEverything() {
        val store = store(FakeFetcher())
        store.download(listOf(track("sc:1"), track("sc:2")))
        poll { store.isDownloaded("sc:1") && store.isDownloaded("sc:2") }
        val files = listOf("sc:1", "sc:2").map { store.localFile(it)!! }
        store.removeAll()
        assertTrue(store.downloaded.value.isEmpty(), "в памяти — сразу")
        assertEquals(0L, store.totalBytes)
        poll { files.none { it.exists() } }
        poll { store(FakeFetcher()).downloaded.value.isEmpty() }
    }

    // MARK: гонки и повторы (ревью A7)

    private fun coverParts() = File(directory, DownloadStore.COVERS_DIR).listFiles { f -> f.extension == "part" }!!.size

    @Test
    fun playlistWithBadRequestKeepsNeighboursAndRetriesOnlyTheFailedRef() {
        val fetcher = FakeFetcher(gated = true)
        val attempts = AtomicInteger()
        fetcher.onFile = { ref ->
            if (ref == "sc:2" && attempts.incrementAndGet() == 1) throw HttpStatus(400, "private-body")
        }
        val store = store(fetcher)
        val tracks = listOf("sc:1", "sc:2", "sc:3", "sc:2").map { track(it) }
        repeat(3) { store.download(tracks) }
        fetcher.open = true
        poll { store.downloaded.value.size == 2 && store.isFailed("sc:2") }
        val first = store.localFile("sc:1")!!
        val last = store.localFile("sc:3")!!
        store.consumeMessage()
        val reason = assertIs<DownloadState.Failed>(store.state("sc:2")).reason
        assertTrue("400" in reason && "private-body" !in reason)
        assertEquals(1, attempts.get())
        store.download(tracks.filter { store.isFailed(it.ref) })
        poll { store.downloaded.value.size == 3 }
        assertEquals(mapOf("sc:1" to 1, "sc:2" to 2, "sc:3" to 1), fetcher.requested.groupingBy { it }.eachCount())
        assertEquals(first, store.localFile("sc:1"))
        assertEquals(last, store.localFile("sc:3"))
        assertTrue(directory.listFiles()!!.none { it.extension == "part" })
        val cold = store(FakeFetcher())
        assertEquals(3, cold.downloaded.value.size)
        assertEquals("ID3", cold.localFile("sc:2")!!.readText())
    }

    @Test
    fun transientFileFailureRefreshesSourceAtMostOnce() {
        val fetcher = FakeFetcher()
        val calls = AtomicInteger()
        fetcher.onFile = { if (calls.incrementAndGet() == 1) throw HttpStatus(503, "") }
        val store = store(fetcher)
        store.download(track("sc:1"))
        poll { !store.isQueued("sc:1") }
        assertEquals(2, fetcher.sources.get())
        assertTrue(store.isDownloaded("sc:1"))
        fetcher.failure = HttpStatus(503, "")
        store.download(track("sc:2"))
        poll { store.isFailed("sc:2") }
        assertEquals(4, fetcher.sources.get())
    }

    @Test
    fun permanentHttpErrorsNeverRefreshAndHideTheResponse() {
        for (status in listOf(400, 401, 403)) {
            val fetcher = FakeFetcher(failure = HttpStatus(status, "signed-payload"))
            val store = store(fetcher)
            store.download(track("sc:1"))
            poll { store.isFailed("sc:1") }
            assertEquals(1, fetcher.sources.get())
            val reason = assertIs<DownloadState.Failed>(store.state("sc:1")).reason
            assertTrue("signed-payload" !in reason && status.toString() in reason && "файл" in reason.lowercase())
        }
    }

    @Test
    fun switchingProfileDropsPendingAndStopsActiveWithoutRemovingSavedFiles() {
        val fetcher = FakeFetcher()
        val user = AtomicInteger(1)
        val store = DownloadStore(fetcher, directory, scope, isOffline = { false }, owner = { user.get().toLong() })
        store.load()
        store.download(track("sc:1"))
        poll { store.isDownloaded("sc:1") }
        fetcher.open = false
        store.schedule(true, null)
        store.download(listOf(track("sc:2"), track("sc:3")))
        poll { fetcher.running.get() == 1 }
        user.incrementAndGet()
        store.accountChanged()
        fetcher.open = true
        poll { fetcher.running.get() == 0 }
        assertEquals(0, store.enqueueReviewed(listOf(track("sc:3")), 1L))
        assertTrue(store.states.value.isEmpty())
        assertEquals(listOf("sc:1"), store.downloaded.value.map { it.ref })
        assertEquals(listOf("sc:1","sc:2"), fetcher.requested.toList())
        store.download(track("sc:2"))
        poll { store.isDownloaded("sc:2") }
    }

    @Test
    fun losingWifiMidTransferWaitsAndDoesNotConsumeRetry() {
        val fetcher = FakeFetcher(gated = true)
        val wifi = java.util.concurrent.atomic.AtomicBoolean(true)
        val store = store(fetcher, mayStart = { wifi.get() })
        store.download(track("sc:4"))
        poll { fetcher.running.get() == 1 }
        wifi.set(false)
        store.resume()
        poll { fetcher.running.get() == 0 && store.state("sc:4") == DownloadState.Queued }
        assertTrue(store.waitingForWifi)
        assertEquals(1, fetcher.sources.get())
        fetcher.open = true
        wifi.set(true)
        store.resume()
        poll { store.isDownloaded("sc:4") }
        assertEquals(2, fetcher.sources.get())
    }

    @Test
    fun removingDuringBackoffPreventsRefresh() {
        val fetcher = FakeFetcher(failure = HttpStatus(503,""))
        val store = store(fetcher)
        store.download(track("sc:1"))
        poll { fetcher.entered.get() > 0 }
        store.remove("sc:1")
        runBlocking { delay(500) }
        assertEquals(1, fetcher.sources.get())
        assertNull(store.state("sc:1"))
        assertFalse(store.isDownloaded("sc:1"))
    }

    @Test
    fun failedTrackIsRememberedAndManualDownloadRetries() {
        val fetcher = FakeFetcher(failure = ServiceError(CANNOT_DOWNLOAD))
        val store = store(fetcher)
        assertFalse(store.isFailed("sc:1"))
        store.download(track("sc:1"))
        poll { store.isFailed("sc:1") }

        fetcher.failure = null
        store.download(track("sc:1"))
        poll { store.isDownloaded("sc:1") }
        assertFalse(store.isFailed("sc:1"), "новая попытка сбросила ошибку")
    }

    @Test
    fun silentDownloadFailsWithoutToastButManualOneToasts() {
        val fetcher = FakeFetcher(failure = ServiceError(CANNOT_DOWNLOAD))
        val store = store(fetcher)
        store.download(track("sc:1"), silent = true)
        poll { store.isFailed("sc:1") }
        settle()
        assertNull(store.message.value, "автоскачивание — тихо")
        assertIs<DownloadState.Failed>(store.state("sc:1"))

        store.download(track("sc:1"))
        poll { store.message.value != null }
    }

    @Test
    fun silentDownloadWhileOfflineDoesNotToast() {
        val store = store(FakeFetcher(), isOffline = { true })
        store.download(track("sc:1"), silent = true)
        assertFalse(store.isQueued("sc:1"))
        assertNull(store.message.value)
    }

    @Test
    fun likedFillSkipsFailedAndNeverToasts() {
        val fetcher = FakeFetcher(failure = ServiceError(CANNOT_DOWNLOAD))
        val store = store(fetcher)
        val settings = object : DownloadSettings {
            override val wifiOnly = true
            override val autoDownloadLiked = true
            override val limitGB = 5
            override val quality = "lossless"
            override val offlineSuggest = true
        }
        val liked = listOf(track("sc:1"), track("yt:2"), track("sp:3"), track("local:4"))
        LikedAutoDownload.fill(liked, store, settings, isUnmetered = true, isOffline = false)
        poll { store.isFailed("sc:1") }
        settle()
        assertEquals(1, fetcher.sources.get(), "yt / sp / local не берутся")
        assertNull(store.message.value)

        LikedAutoDownload.fill(liked, store, settings, isUnmetered = true, isOffline = false)
        settle()
        assertEquals(1, fetcher.sources.get(), "упавший не по кругу")
        assertTrue(LikedAutoDownload.missing(liked, store).isEmpty())
    }

    @Test
    fun parallelDownloadsOfOneAlbumShareOneWholeCover() {
        val fetcher = FakeFetcher().apply { coverOpen = false }
        val store = store(fetcher)
        val cover = "https://i1.sndcdn.com/artworks-a-t500x500.jpg"
        store.download(listOf(track("sc:1", cover = cover), track("sc:2", cover = cover)))
        poll { store.isDownloaded("sc:1") && store.isDownloaded("sc:2") }
        poll { fetcher.coverFetches.get() >= 1 }
        settle()
        assertEquals(1, fetcher.coverFetches.get(), "вторая загрузка ждёт первую, а не качает то же")
        assertNull(store.localCover(cover), "недокачанной обложки нет")

        fetcher.coverOpen = true
        poll { store.localCover(cover) != null }
        poll { store.quality("sc:2") != null && coverParts() == 0 }
        settle()
        val file = store.localCover(cover)!!
        assertEquals(listOf<Byte>(1, 2, 3), file.readBytes().toList())
        assertEquals(1, fetcher.coverFetches.get())
        assertEquals(0, coverParts())
        val reloaded = store(FakeFetcher())
        assertNotNull(reloaded.localCover(cover), "обложка записана за обоими треками")
        store.remove("sc:1")
        settle()
        assertTrue(file.exists(), "обложка нужна второму треку")
    }

    @Test
    fun failedCoverOfOneDownloadDoesNotLeaveOrDeleteOthers() {
        val fetcher = FakeFetcher().apply {
            coverOpen = false
            coverFailures.set(1)
        }
        val store = store(fetcher)
        val cover = "https://i1.sndcdn.com/artworks-b-t500x500.jpg"
        store.download(listOf(track("sc:1", cover = cover), track("sc:2", cover = cover)))
        poll { store.isDownloaded("sc:1") && store.isDownloaded("sc:2") }
        fetcher.coverOpen = true
        poll { store.localCover(cover) != null }
        settle()
        assertEquals(2, fetcher.coverFetches.get(), "владелец не скачал — ждавший качает сам")
        assertEquals(0, coverParts())
        assertEquals(listOf<Byte>(1, 2, 3), store.localCover(cover)!!.readBytes().toList())
    }

    @Test
    fun removingCoverOwnerWhileCoverFetchKeepsCoverForTheOther() {
        val fetcher = FakeFetcher().apply { coverOpen = false }
        val store = store(fetcher)
        val cover = "https://i1.sndcdn.com/artworks-c-t500x500.jpg"
        store.download(listOf(track("sc:1", cover = cover), track("sc:2", cover = cover)))
        poll { store.isDownloaded("sc:1") && store.isDownloaded("sc:2") }
        poll { fetcher.coverFetches.get() >= 1 }
        store.remove("sc:1")
        fetcher.coverOpen = true
        poll { store.localCover(cover) != null }
        assertTrue(store.isDownloaded("sc:2"))
        settle()
        assertTrue(store.localCover(cover)!!.exists())
        assertEquals(0, coverParts())
    }

    @Test
    fun localCoverIsNullWhenFileIsGone() {
        val fetcher = FakeFetcher()
        val store = store(fetcher)
        val cover = "https://example.com/gone.jpg"
        store.download(track("sc:1", cover = cover))
        poll { store.localCover(cover) != null }
        store.localCover(cover)!!.delete()
        assertNull(store.localCover(cover))
    }

    @Test
    fun removeRightBeforeSaveCommitLeavesNoEntryAndNoFile() {
        val fetcher = FakeFetcher()
        val store = store(fetcher)
        val saved = mutableListOf<String>()
        store.onSaved = { saved.add(it.ref) }
        store.beforeCommit = { ref -> if (ref == "sc:1") store.remove(ref) }
        store.download(track("sc:1"))
        poll { !store.isQueued("sc:1") && fetcher.entered.get() == 1 }
        settle()
        assertFalse(store.isDownloaded("sc:1"))
        assertTrue(store.downloaded.value.isEmpty())
        assertNull(store.state("sc:1"))
        assertNull(store.message.value)
        assertTrue(saved.isEmpty())
        assertEquals(emptyList(), directory.listFiles { f -> f.extension != "json" && f.isFile }!!.toList(), "файла не осталось")
        assertTrue(store(FakeFetcher()).downloaded.value.isEmpty())
    }

    @Test
    fun removeAllRightBeforeSaveCommitLeavesNothing() {
        val fetcher = FakeFetcher()
        val store = store(fetcher)
        store.beforeCommit = { store.removeAll() }
        store.download(track("sc:1"))
        poll { !store.isQueued("sc:1") && fetcher.entered.get() == 1 }
        settle()
        assertFalse(store.isDownloaded("sc:1"))
        assertEquals(emptyList(), directory.listFiles { f -> f.extension != "json" && f.isFile }!!.toList())
    }

    @Test
    fun errorAfterSaveWhileOfflineDoesNotRequeueSavedTrack() {
        var offline = false
        val fetcher = FakeFetcher()
        val store = store(fetcher, isOffline = { offline })
        store.onSaved = {
            offline = true
            throw IOException("сломался текст песни")
        }
        store.download(track("sc:1"))
        poll { store.isDownloaded("sc:1") }
        poll { !store.isQueued("sc:1") }
        settle()
        offline = false
        store.resume()
        settle()
        assertEquals(1, fetcher.entered.get(), "скачанный второй раз не качается")
        assertTrue(store.isDownloaded("sc:1"))
        assertTrue(store.states.value.isEmpty())
    }

    @Test
    fun removeAndRemoveAllDoNotBlockOnDisk() {
        val store = store(FakeFetcher())
        store.download(listOf(track("sc:1"), track("sc:2"), track("sc:3")))
        poll { listOf("sc:1", "sc:2", "sc:3").all(store::isDownloaded) }
        store.remove("sc:1")
        assertEquals(listOf("sc:3", "sc:2").toSet(), store.downloaded.value.map { it.ref }.toSet())
        store.removeAll()
        assertTrue(store.downloaded.value.isEmpty())
        poll { directory.listFiles { f -> f.extension == "mp3" }!!.isEmpty() }
        poll { store(FakeFetcher()).downloaded.value.isEmpty() }
    }

    @Test
    fun diskIsReadOnLoadNotInConstructor() {
        val first = store(FakeFetcher(), fetchesCovers = false)
        first.download(track("sc:1", cover = "https://example.com/c.jpg"))
        poll { first.isDownloaded("sc:1") }
        val file = first.localFile("sc:1")!!

        val cold = DownloadStore(FakeFetcher(), directory, scope, { true }, { false }, Dispatchers.IO, true)
        assertTrue(cold.downloaded.value.isEmpty())
        assertFalse(cold.isDownloaded("sc:1"))
        assertNull(cold.localFile("sc:1"))
        assertNull(cold.quality("sc:1"))
        assertEquals(0L, cold.totalBytes)
        assertTrue(cold.states.value.isEmpty())

        cold.load()
        assertEquals(listOf("sc:1"), cold.downloaded.value.map { it.ref })
        assertEquals(file, cold.localFile("sc:1"))
        cold.load()
        assertEquals(1, cold.downloaded.value.size, "повторный load ничего не меняет")
    }

    @Test
    fun downloadAndRemoveBeforeLoadWaitForIt() {
        val first = store(FakeFetcher())
        first.download(listOf(track("sc:1"), track("sc:2")))
        poll { first.isDownloaded("sc:1") && first.isDownloaded("sc:2") }

        val fetcher = FakeFetcher()
        val cold = DownloadStore(fetcher, directory, scope, { true }, { false }, Dispatchers.IO, false)
        cold.download(track("sc:1"))
        cold.remove("sc:2")
        poll { cold.downloaded.value.map { it.ref } == listOf("sc:1") }
        settle()
        assertEquals(0, fetcher.entered.get(), "скачанный до чтения диска не качается заново")
        assertFalse(cold.isDownloaded("sc:2"))
    }

    @Test
    fun leftoverPartFilesAreCleanedOnStart() {
        directory.mkdirs()
        val part = File(directory, "sc_9.part").also { it.writeText("хвост") }
        store(FakeFetcher())
        assertFalse(part.exists())
    }

    @Test
    fun coversVersionGrowsWhenCoverArrivesAndWhenItIsRemoved() {
        val store = store(FakeFetcher())
        val cover = "https://i1.sndcdn.com/artworks-v-t500x500.jpg"
        val before = store.coversVersion.value

        store.download(track("sc:1", cover = cover))
        poll { store.localCover(cover) != null }
        val afterCover = store.coversVersion.value
        assertTrue(afterCover > before, "докачалась обложка — версия выросла, CoverImage подхватит файл")

        store.remove("sc:1")
        assertTrue(store.coversVersion.value > afterCover, "обложку стёрли — версия снова выросла")
    }

    // MARK: - Готовый файл (с ПК)

    @Test
    fun adoptedFileBecomesDownloadedWithItsQualityAndSavedHook() = runBlocking {
        val store = store(FakeFetcher(), fetchesCovers = false)
        val saved = mutableListOf<String>()
        store.onSaved = { saved += it.ref }
        val part = File(directory.parentFile, "pc.part").also { it.writeBytes("fLaC-тело".toByteArray()) }

        store.adopt(track("sc:7"), part, mime = "audio/mpeg", quality = "С ПК")

        assertTrue(store.isDownloaded("sc:7"))
        assertEquals("С ПК", store.quality("sc:7"))
        assertEquals("flac", store.localFile("sc:7")?.extension, "расширение — по содержимому, а не по MIME")
        assertEquals(listOf("sc:7"), saved)
        assertEquals(listOf("sc:7"), store.downloaded.value.map { it.ref })
        assertFalse(part.exists(), "файл перемещён, а не скопирован")
    }

    @Test
    fun adoptFallsBackToMimeExtensionAndKeepsGivenQuality() = runBlocking {
        val store = store(FakeFetcher(), fetchesCovers = false)
        val part = File(directory.parentFile, "pc.part").also { it.writeBytes("???".toByteArray()) }

        store.adopt(track("sc:8"), part, mime = "audio/mp4", quality = "FLAC")

        assertEquals("m4a", store.localFile("sc:8")?.extension)
        assertEquals("FLAC", store.quality("sc:8"))
    }

    @Test
    fun adoptWorksBeforeTheDiskWasRead() = runBlocking {
        val cold = DownloadStore(FakeFetcher(), directory, scope, { true }, { false }, Dispatchers.IO, false)
        val part = File(directory.parentFile, "pc.part").also { it.writeBytes("ID3".toByteArray()) }

        cold.adopt(track("sc:9"), part, quality = "С ПК")

        assertTrue(cold.isDownloaded("sc:9"))
        assertTrue(File(directory, DownloadStore.INDEX_NAME).exists(), "запись попала в индекс")
    }

    @Test
    fun adoptOfAlreadyDownloadedTrackJustDropsTheFile() = runBlocking {
        val store = store(FakeFetcher(), fetchesCovers = false)
        val first = File(directory.parentFile, "one.part").also { it.writeBytes("ID3-one".toByteArray()) }
        store.adopt(track("sc:1"), first, quality = "MP3")
        val original = store.localFile("sc:1")!!.readBytes()
        val second = File(directory.parentFile, "two.part").also { it.writeBytes("ID3-two".toByteArray()) }

        store.adopt(track("sc:1"), second, quality = "С ПК")

        assertFalse(second.exists(), "лишний файл убран")
        assertEquals(original.toList(), store.localFile("sc:1")!!.readBytes().toList(), "скачанное не тронуто")
        assertEquals("MP3", store.quality("sc:1"))
    }
}
