package com.folzy.sonar.playback.blend

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.folzy.sonar.SonarApp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Только локальные файлы. Не открывает MediaSession, не меняет основную очередь. */
internal object ClipOutput {
    fun file(context: Context, ref: String): File? {
        val file = SonarApp.downloads.localFile(ref) ?: SonarApp.waveCache.localFile(ref)
            ?: BlendStitchCache(File(context.cacheDir, BlendAnalysisHub.STITCH_DIR)).localFile(ref)
        return file?.takeIf { it.isFile && it.canRead() && it.length() > 0 }
    }

    suspend fun render(clip: TransitionClip, a: String, b: String, context: Context) = withContext(Dispatchers.IO) {
        val runtime = Runtime.getRuntime()
        val free = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        require(clip.frames * 8L + 24L * 1024 * 1024 < free)
        val data = FloatArray(clip.frames * 2)
        val decoder = MediaCodecBlendDecoder()
        for (first in listOf(true, false)) {
            val ref = if (first) a else b
            StitchReaders.reading(ref) {
                val local = checkNotNull(file(context, ref))
                val stamp = local.length() to local.lastModified()
                decoder.readClip(local, clip.Deck(first, data))
                check(local == file(context, ref) && stamp == (local.length() to local.lastModified()))
            }
        }
        clip.finish(data)
        data
    }

    suspend fun play(context: Context, data: ClipComparison, permitted: () -> Boolean) = withContext(Dispatchers.IO) {
        if (!permitted()) return@withContext
        val rate = TransitionClip.RATE
        val mask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_FLOAT
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val manager = context.getSystemService(AudioManager::class.java)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setOnAudioFocusChangeListener { if (it < 0) cancel() }.build()
        check(manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        try {
            val track = AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setEncoding(encoding).setChannelMask(mask).setSampleRate(rate).build())
                .setBufferSizeInBytes(maxOf(rate, AudioTrack.getMinBufferSize(rate, mask, encoding))).build()
            try {
                currentCoroutineContext().ensureActive()
                if (!permitted()) return@withContext
                track.play()
                withTimeout(5000L + data.frames * 1000L / rate) {
                    val block = FloatArray(960)
                    var queued = 0
                    while (true) {
                        val size = data.read(block)
                        if (size == 0) break
                        queued += size / 2
                        var pos = 0
                        while (pos < size) {
                            ensureActive()
                            if (!permitted()) return@withTimeout
                            val n = track.write(block, pos, size - pos, AudioTrack.WRITE_NON_BLOCKING)
                            check(n >= 0)
                            if (n == 0) delay(5) else pos += n
                        }
                    }
                    while (permitted() && track.playbackHeadPosition < queued) delay(12)
                }
            } finally {
                try { track.pause(); track.flush() } finally { track.release() }
            }
        } finally {
            manager.abandonAudioFocusRequest(request)
        }
    }
}
