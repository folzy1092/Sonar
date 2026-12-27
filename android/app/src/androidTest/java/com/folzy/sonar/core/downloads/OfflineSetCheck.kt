package com.folzy.sonar.core.downloads

import android.content.Context
import android.provider.Settings
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.blend.SetInput
import com.folzy.sonar.core.blend.SetSlots
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.offline.DownloadAllLogic
import com.folzy.sonar.features.offline.DownloadAllPlan
import com.folzy.sonar.playback.LocalAudio
import com.folzy.sonar.playback.LocalSources
import com.folzy.sonar.playback.blend.AudioStorage
import com.folzy.sonar.playback.blend.BlendAnalysisFiles
import com.folzy.sonar.playback.blend.BlendSetOffline
import com.folzy.sonar.playback.blend.BlendSetState
import com.folzy.sonar.playback.blend.StitchReaders
import com.folzy.sonar.playback.blend.issue
import com.folzy.sonar.playback.localFirst
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Только синтетические файлы в отдельном каталоге. Считаем отдельно выбор источника и открытия Media3. */
@UnstableApi
internal suspend fun checkOfflineSet(context: Context): String {
    check(SonarApp.account.user == null && SonarApp.offline.isOn && OfflineFlag.isOn)
    fun airplane() = Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
    check(airplane())
    val blocked = OfflineFlag.blocked
    val external = AtomicInteger()
    val reads = AtomicInteger()
    val fetches = AtomicInteger()
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "trip-set").toFile()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val player = withContext(Dispatchers.Main) {
        val factory = DataSource.Factory {
            val local = FileDataSource()
            object : DataSource by local {
                override fun open(dataSpec: DataSpec): Long {
                    if (dataSpec.uri.scheme != "file") {
                        external.incrementAndGet()
                        error("nonlocal")
                    }
                    reads.incrementAndGet()
                    return local.open(dataSpec)
                }
            }
        }
        ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(factory)).build()
            .apply { volume = 0.1f }
    }
    try {
        val tracks = (1..3).map { Track("sc:trip$it", "Trip $it", "Test", durationMs = 4000) }
        val folder = File(root, "saved")
        val cache = File(root, "stitches").apply { mkdirs() }
        val wave = File(root, "wave")
        fun cacheFile(ref: String) = File(cache, BlendAnalysisFiles.stem(ref) + ".wav")
        val playing = "sc:trip-current"
        val next = "sc:trip-next"
        val reading = "sc:trip-analyze"
        val song = cacheFile(playing).apply { writeBytes(signal(330, 12)) }
        val extras = listOf(next, reading, "sc:old1", "sc:old2")
        for (ref in extras) cacheFile(ref).writeBytes(signal(220, 4))
        fun bytes(dir: File) = dir.listFiles().orEmpty().filter { it.extension == "wav" }.sumOf { it.length() }
        val budget = bytes(cache) + 2 * cacheFile(next).length()
        val fetcher = object : DownloadFetcher {
            override suspend fun source(track: Track) = DownloadSource(track.ref, "wav", "PCM")
            override suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit) {
                fetches.incrementAndGet()
                val audio = signal(330 + 110 * url.last().digitToInt(), 4)
                if (bytes(folder) + bytes(cache) + audio.size > budget) {
                    destination.writeBytes(audio.copyOf(96))
                    throw ErrnoException("write", OsConstants.ENOSPC)
                }
                destination.writeBytes(audio)
            }
        }
        val store = DownloadStore(fetcher, folder, scope, isOffline = { false })
        store.load()
        store.schedule(true, null)
        store.download(tracks)
        suspend fun waitFor(test: () -> Boolean) = withTimeout(8_000) { while (!test()) delay(25) }
        waitFor { store.isFailed(tracks.last().ref) && store.downloaded.value.size == 2 }
        fun plan() = DownloadAllLogic.plan(tracks, store::isDownloaded, store::isQueued, "high",
            budget - bytes(cache) - store.totalBytes)
        check(plan() is DownloadAllPlan.NoSpace)
        val first = withContext(Dispatchers.Main) {
            player.setMediaItem(MediaItem.Builder().setMediaId(playing).setUri(song.toURI().toString()).build())
            player.prepare()
            player.play()
            waitFor { player.isPlaying && player.audioFormat != null && player.currentPosition >= 250 }
            player.currentPosition
        }
        val current = withContext(Dispatchers.Main) { checkNotNull(player.currentMediaItem?.mediaId) }
        val storage = AudioStorage(folder, wave, cache, { setOf(current, next) })
        val old = bytes(cache)
        val freed = StitchReaders.reading(reading) {
            val snapshot = storage.snapshot()
            check(snapshot.candidates.keys == extras.takeLast(2).map(::cacheFile).toSet())
            val removed = checkNotNull(storage.clear(snapshot) { true })
            check(removed == snapshot.available && old - bytes(cache) == removed)
            removed
        }
        check(song.exists() && cacheFile(next).exists() && cacheFile(reading).exists())
        val retry = plan() as DownloadAllPlan.Start
        check(retry.tracks == listOf(tracks.last()))
        store.download(retry.tracks)
        waitFor { store.downloaded.value.size == 3 && store.states.value.isEmpty() }
        check(fetches.get() == 4 && folder.listFiles().orEmpty().none { it.extension == "part" })
        val after = withContext(Dispatchers.Main) {
            waitFor { player.currentPosition > first + 300 }
            check(player.isPlaying && player.currentMediaItem?.mediaId == playing && player.playerError == null)
            player.currentPosition
        }
        Log.i("SonarTrip", "ENOSPC freed=$freed current=$first..$after")
        val cold = DownloadStore(fetcher, folder, scope, isOffline = { true })
        cold.load()
        val snapshot = BlendSetState(name = "Trip", tracks = tracks, done = tracks.size)
        val input = tracks.mapIndexed { i, track -> SetInput(track.ref, listOf(110.0, 130.0, 120.0)[i], 0, -14.0) }
        val order = SetSlots.order(input, tracks.indices.toList(), emptySet(), SetCurve.RISE, false)
        val result = SetSlots.rank(input, order)
        val verified = BlendSetOffline(cold::localFile, { cold.downloaded.value }, { null }).check(snapshot, result)
        check(verified.ready == 3 && verified.bytes == bytes(folder) && verified.bytes == cold.totalBytes)
        check(snapshot.issue(result, tracks, false, true, cold::isDownloaded) == null)
        val resolve = localFirst({ _, _, _, _ -> external.incrementAndGet(); error("network") }, object : LocalSources {
            override fun downloaded(ref: String) = cold.localFile(ref)?.let { LocalAudio(it, "PCM") }
            override fun waveCached(ref: String): LocalAudio? = null
        })
        val playlist = order.map {
            val track = tracks[it]
            val source = resolve(track, false, false, false)
            MediaItem.Builder().setMediaId(track.ref).setUri(source.url).build()
        }
        val played = linkedMapOf<String, Long>()
        withContext(Dispatchers.Main) {
            player.setMediaItems(playlist, true)
            player.prepare()
            player.play()
            withTimeout(25_000) {
                while (player.playbackState != Player.STATE_ENDED) {
                    check(OfflineFlag.isOn && player.playerError == null)
                    if (player.isPlaying && player.audioFormat != null) {
                        played[checkNotNull(player.currentMediaItem?.mediaId)] = player.currentPosition
                    }
                    delay(25)
                }
            }
        }
        check(played.keys.toList() == order.map { tracks[it].ref } && played.values.all { it >= 3500 })
        check(reads.get() >= 4 && external.get() == 0 && fetches.get() == 4 && OfflineFlag.blocked == blocked && airplane())
        return "TRIAL14 ENOSPC preview=actual=$freed current=$first..$after set=$order ms=${played.values}" +
            " bytes=${verified.bytes} fileReads=${reads.get()} external=0 blockedDelta=0 airplane=1"
    } finally {
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { player.release() }
        scope.cancel()
        root.deleteRecursively()
    }
}

/** Тихий тестовый тон PCM16, 8 кГц. */
private fun signal(hz: Int, seconds: Int): ByteArray {
    val bytes = 16000 * seconds
    val buf = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000)
        .putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
    repeat(bytes / 2) { buf.putShort((900 * sin(2 * PI * hz * it / 8000)).toInt().toShort()) }
    return buf.array()
}
