package com.folzy.sonar.core.downloads

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.HttpStatus
import com.folzy.sonar.features.menus.trackShareIntent
import com.folzy.sonar.features.offline.DownloadAllLogic
import com.folzy.sonar.features.offline.DownloadAllPlan
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Только тестовый APK. В авиарежиме выполняет очередь A/B/C и читает файлы системным декодером. */
class OfflineDownloadCheck : Instrumentation() {
    private var mode: String? = null
    override fun onCreate(arguments: Bundle?) {
        mode = arguments?.getString("mode")
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = runCatching {
            if (mode == "slow-line") {
                waitForIdleSync()
                runBlocking { withTimeout(45_000) { checkSlowLine(targetContext) } }
            } else if (mode == "trip") {
                waitForIdleSync()
                runBlocking { withTimeout(60_000) { checkOfflineSet(targetContext) } }
            } else checkPlaylist()
        }
        val message = result.fold({ "PASS $it" }, { "FAIL ${it.javaClass.simpleName} ${it.stackTrace.firstOrNull()}" })
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", message)
        })
    }

    private fun checkPlaylist(): String {
        val dir = java.nio.file.Files.createTempDirectory(targetContext.cacheDir.toPath(), "offline-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val calls = ConcurrentLinkedQueue<String>()
        val attempts = AtomicInteger()
        val fetcher = object : DownloadFetcher {
            override suspend fun source(track: Track): DownloadSource {
                calls.add(track.ref)
                return DownloadSource(track.ref, "wav", "PCM")
            }

            override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) {
                delay(75)
                destination.writeBytes(silence())
                if (url == "sc:2" && attempts.incrementAndGet() == 1) throw HttpStatus(400, "")
            }
        }
        try {
            val store = DownloadStore(fetcher, dir, scope, isOffline = { false })
            store.load()
            val tracks = (1..3).map { Track(ref = "sc:$it", title = "Test $it", artist = "Studio", durationMs = 4000) }
            repeat(3) { store.download(tracks + tracks[1]) }
            await { store.downloaded.value.size == 2 && store.isFailed("sc:2") }
            val summary = DownloadAllLogic.summary(tracks, store.downloaded.value.map { it.ref }.toSet(), store.states.value)
            check(summary.ready == 2 && summary.failed == listOf(tracks[1]))
            store.download(summary.failed)
            await { store.downloaded.value.size == 3 && store.states.value.isEmpty() }
            check(calls.groupingBy { it }.eachCount() == mapOf("sc:1" to 1, "sc:2" to 2, "sc:3" to 1))
            check(dir.listFiles()!!.none { it.extension == "part" })
            val cold = DownloadStore(fetcher, dir, scope, isOffline = { true })
            cold.load()
            val positions = tracks.map { seek(checkNotNull(cold.localFile(it.ref))) }
            check(calls.size == 4)
            val link = "https://try-sonar.ru/t/aB3dE9z"
            val send = checkNotNull(trackShareIntent(tracks[1], link))
            check(send.action == Intent.ACTION_SEND && send.type == "text/plain")
            check(send.getStringExtra(Intent.EXTRA_TEXT) == "Studio — Test 2\n$link")
            check(Intent.createChooser(send, "Test").action == Intent.ACTION_CHOOSER)
            val freed = recoverSpace(dir, scope, tracks)
            return "A=1 B=2 C=1 parts=0 offlineSeekMs=$positions chooser=created freedBytes=$freed"
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    /** TRIAL14. Ограничиваем только тестовый каталог, память самого телефона не заполняем. */
    private fun recoverSpace(root: File, scope: CoroutineScope, tracks: List<Track>): Long {
        val audio = silence()
        val dir = File(root, "trip")
        val cacheDir = File(root, "cache")
        val budget = audio.size * 5L
        val cached = object : DownloadFetcher {
            override suspend fun source(track: Track) = DownloadSource(track.ref, "wav", "PCM")
            override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) {
                destination.writeBytes(audio)
            }
        }
        val cache = DownloadStore(cached, cacheDir, scope, isOffline = { false })
        cache.load()
        cache.download(tracks)
        await { cache.downloaded.value.size == 3 && cache.states.value.isEmpty() }
        val limited = object : DownloadFetcher by cached {
            override suspend fun fetch(source: DownloadSource, destination: File, progress: (Double) -> Unit) {
                val used = dir.listFiles().orEmpty().filter { it.extension == "wav" }.sumOf { it.length() }
                if (used + cache.totalBytes + audio.size > budget) {
                    destination.writeBytes(audio.take(128).toByteArray())
                    throw android.system.ErrnoException("write", android.system.OsConstants.ENOSPC)
                }
                destination.writeBytes(audio)
            }
        }
        val store = DownloadStore(limited, dir, scope, isOffline = { false })
        store.load()
        store.schedule(true, null)
        store.download(tracks)
        await { store.isFailed(tracks.last().ref) && store.downloaded.value.size == 2 }
        fun plan() = DownloadAllLogic.plan(tracks, store::isDownloaded, store::isQueued, "high",
            budget - cache.totalBytes - store.totalBytes)
        check(plan() is DownloadAllPlan.NoSpace)
        val before = cache.totalBytes
        val removed = tracks.take(2).map { checkNotNull(cache.localFile(it.ref)) }
        val expected = removed.sumOf { it.length() }
        tracks.take(2).forEach { cache.remove(it.ref) }
        await { removed.none { it.exists() } }
        check(before - cache.totalBytes == expected && cache.localFile(tracks.last().ref) != null)
        val retry = plan() as DownloadAllPlan.Start
        check(retry.tracks == listOf(tracks.last()))
        store.download(retry.tracks)
        await { store.downloaded.value.size == 3 && store.states.value.isEmpty() }
        val offline = DownloadStore(limited, dir, scope, isOffline = { true })
        offline.load()
        check(offline.totalBytes == tracks.sumOf { checkNotNull(offline.localFile(it.ref)).length() })
        check(dir.listFiles()!!.none { it.extension == "part" })
        seek(checkNotNull(offline.localFile(tracks.last().ref)))
        return expected
    }

    private fun await(done: () -> Boolean) = runBlocking {
        withTimeout(5000) { while (!done()) delay(20) }
    }

    private fun seek(file: File): Int {
        val player = MediaPlayer()
        try {
            val sought = CountDownLatch(1)
            val ended = CountDownLatch(1)
            player.setVolume(0f, 0f)
            player.setDataSource(file.path)
            player.prepare()
            player.setOnSeekCompleteListener { sought.countDown() }
            player.setOnCompletionListener { ended.countDown() }
            player.seekTo(3500L, MediaPlayer.SEEK_CLOSEST)
            check(sought.await(3, TimeUnit.SECONDS))
            val position = player.currentPosition
            check(position in 3300..4000)
            player.start()
            check(ended.await(3, TimeUnit.SECONDS))
            return position
        } finally {
            player.release()
        }
    }

    /** Четыре секунды тишины, моно PCM16, 8 кГц. */
    private fun silence(): ByteArray {
        val size = 64000
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(size).array()
    }
}
