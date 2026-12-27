package com.folzy.sonar.core.downloads

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.SoundFx
import com.folzy.sonar.playback.fx.StereoSignal
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer

/** Общий ограниченный канал для двух настоящих читателей OkHttp. Ответы только из памяти,
 * нет DNS, удалённых адресов, переключения офлайна приложения или системной сети. */
private class SlowLine : Interceptor {
    companion object {
        const val ROOT = "https://o06.invalid/"
        const val BYTES_PER_SECOND = 64_000
    }
    private val stream = tone(24)
    private val download = tone(3)
    private var until = 0L
    val streams = AtomicInteger()
    val jobs = AtomicInteger()
    val peak = AtomicInteger()
    val audioBytes = AtomicLong()
    val fileBytes = AtomicLong()
    val simultaneous = AtomicLong()
    val requests = ConcurrentLinkedQueue<String>()

    private fun tone(seconds: Int): ByteArray {
        val rate = 8000
        val frames = seconds * rate
        val data = ByteBuffer.allocate(frames * 2 + 44).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(frames * 2 + 36).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { data.putShort((950 * sin(2 * PI * it * 440 / rate)).toInt().toShort()) }
        return data.array()
    }

    private fun reserve(bytes: Int) {
        val wait = synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            until = maxOf(until, now) + (bytes * 1000L + BYTES_PER_SECOND - 1) / BYTES_PER_SECOND
            until - now
        }
        Thread.sleep(wait)
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        check(request.url.host == "o06.invalid")
        val name = request.url.pathSegments.last()
        val audio = name == "audio.wav"
        val data = if (audio) stream else download
        val offset = request.header("Range")?.substringAfter("bytes=")?.substringBefore("-")?.toIntOrNull() ?: 0
        require(offset in data.indices)
        if (audio) streams.incrementAndGet() else {
            val count = jobs.incrementAndGet()
            peak.updateAndGet { maxOf(it, count) }
            requests.add(name)
        }
        val source = object : Source {
            private var index = offset
            private var closed = false
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (index == data.size) return -1
                val n = minOf(byteCount, 1024L, (data.size - index).toLong()).toInt()
                if (n == 0) return 0L
                reserve(n)
                if (chain.call().isCanceled()) throw IOException("cancelled")
                sink.write(data, index, n)
                index += n
                if (audio) audioBytes.addAndGet(n.toLong()) else {
                    fileBytes.addAndGet(n.toLong())
                    if (streams.get() != 0) simultaneous.addAndGet(n.toLong())
                }
                return n.toLong()
            }
            override fun timeout() = Timeout.NONE
            override fun close() {
                if (!closed) {
                    closed = true
                    (if (audio) streams else jobs).decrementAndGet()
                }
            }
        }
        val size = data.size - offset
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
            .code(if (offset == 0) 200 else 206)
            .header("Content-Length", size.toString()).header("Content-Type", "audio/wav")
            .apply { if (offset != 0) header("Content-Range", "bytes $offset-${data.lastIndex}/${data.size}") }
            .body(source.buffer().asResponseBody("audio/wav".toMediaType(), size.toLong())).build()
    }
}

@UnstableApi
internal suspend fun checkSlowLine(context: Context): String {
    val line = SlowLine()
    // Локальный ответ формируем до любых сетевых перехватчиков. proceed() не вызывается.
    val client = Http.client.newBuilder().apply { interceptors().add(0, line) }.build()
    val files = HttpFileDownloader(client)
    val fetcher = object : DownloadFetcher {
        override suspend fun source(track: Track) = DownloadSource(SlowLine.ROOT + track.ref.substringAfter(':'), "wav", "PCM")
        override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) =
            files.download(url, destination, progress)
    }
    val temp = Files.createTempDirectory(context.cacheDir.toPath(), "slow-line").toFile()
    val scopeJob = SupervisorJob()
    val scope = CoroutineScope(scopeJob + Dispatchers.IO)
    val store = DownloadStore(fetcher, temp, scope, isOffline = { false }).apply { load() }
    val weak = NetworkState(isOnline = true, isUnmetered = true, slow = true)
    val tracks = (1..3).map { Track(ref = "sc:$it", title = "Tone $it", artist = "Studio", durationMs = 3000) }
    try {
        return withContext(Dispatchers.Main) {
            check(!StereoSignal.busy(PlaybackService.state.value))
            val fx = SoundFx()
            val player = ExoPlayer.Builder(context, fx.renderersFactory(context))
                .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(client))).build()
            var underruns = 0
            var stalls = 0
            var started = false
            suspend fun await(test: () -> Boolean) = withTimeout(12_000) {
                while (!test()) {
                    player.playerError?.let { throw it }
                    delay(40)
                }
            }
            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long,
                    elapsedSinceLastFeedMs: Long) { if (started) underruns++ }
            })
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (started && player.playWhenReady && playbackState == Player.STATE_BUFFERING) stalls++
                }
            })
            try {
                player.setMediaItem(MediaItem.fromUri(SlowLine.ROOT + "audio.wav"))
                player.prepare()
                player.play()
                await { player.isPlaying && player.currentPosition > 100 }
                started = true
                val start = player.currentPosition
                store.schedule(weak.limited, "sc:3")
                store.download(tracks)
                await { line.fileBytes.get() >= 8192 }
                check(line.requests.first() == "3")
                store.pauseByUser(true)
                await { line.jobs.get() == 0 && store.states.value.values.all { it == DownloadState.Queued } }
                val held = line.fileBytes.get()
                val audible = player.currentPosition
                store.audioWaiting(true)
                store.schedule(false, "sc:2")
                store.resume()
                store.schedule(weak.limited, "sc:2")
                store.audioWaiting(false)
                delay(500)
                check(store.paused.value && held == line.fileBytes.get() && player.currentPosition > audible + 200)
                player.pause()
                val requested = player.currentPosition
                // Обновление позиции из аудиопотока приходит после вызова pause на главном потоке.
                delay(150)
                check(!player.playWhenReady && !player.isPlaying)
                val paused = player.currentPosition
                store.pauseByUser(false)
                await { line.fileBytes.get() >= held + 8192 }
                val heldPosition = player.currentPosition
                val report = "pause=$requested→$paused→$heldPosition wanted=${player.playWhenReady}" +
                    " playing=${player.isPlaying} order=${line.requests.joinToString()}"
                android.util.Log.i("StudioSlow", report)
                check(!player.playWhenReady && !player.isPlaying && heldPosition == paused)
                check(line.requests.last() == "2")
                player.play()
                await { store.downloaded.value.size == 3 && player.currentPosition > paused + 500 }
                check(player.isPlaying && player.playerError == null && line.peak.get() == 1)
                android.util.Log.i("StudioSlow", "stalls=$stalls underruns=$underruns overlap=${line.simultaneous.get()}")
                check(line.simultaneous.get() > 16384 && stalls == 0 && underruns == 0)
                check(tracks.all { store.localFile(it.ref)?.length() == 48044L })
                check(temp.listFiles().orEmpty().none { it.extension == "part" })
                "O06 512kbps audio=${line.audioBytes.get()} files=${line.fileBytes.get()} overlap=${line.simultaneous.get()}" +
                    " order=${line.requests.joinToString()} jobs=${line.peak.get()} stalls=$stalls underruns=$underruns" +
                    " held=$held pos=$start→${player.currentPosition} pause=$requested→$paused→$heldPosition"
            } finally {
                player.release()
                fx.route.close()
            }
        }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) {
            scopeJob.cancelAndJoin()
            temp.deleteRecursively()
        }
    }
}
