package com.folzy.sonar.playback.fx

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaybackState
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Статический двухсекундный буфер. Ни плеер, ни текущий пресет в тестовом тракте не участвуют. */
internal object StereoSignal {
    const val PEAK = 0.035
    const val HZ = 440
    enum class Side { LEFT, RIGHT }
    enum class Result { COMPLETE, BUSY, MUTED, ERROR }

    fun side(frame: Int, rate: Int) = if (frame < rate) Side.LEFT else Side.RIGHT

    fun render(rate: Int): FloatArray {
        require(rate == 44_100 || rate == 48_000)
        val frames = rate / 4
        val samples = FloatArray(rate * 4)
        for (k in 0 until frames) {
            val envelope = sin(PI * k / frames)
            val sample = (PEAK * envelope * envelope * sin(2 * PI * HZ * k / rate)).toFloat()
            samples[2 * (frames + k)] = sample
            samples[2 * (rate + frames + k) + 1] = sample
        }
        return samples
    }

    fun busy(state: PlaybackState) = state.isPlaying || state.isLoading || state.waitingForAudio || state.isRecap

    /** Учитываем и временное затухание Sonar, и громкость активной деки. Системную громкость применит сам Android. */
    fun level(muted: Boolean, player: Float, external: Float): Float =
        if (muted || !player.isFinite() || !external.isFinite()) 0f else minOf(player, external).coerceIn(0f, 1f)
}

internal object StereoCheck {
    private val gate = Mutex()

    /** Чтение плеера и решение о старте — только на главном потоке. */
    private fun busy(): Boolean {
        val service = PlaybackCommands.handoffService()
        return StereoSignal.busy(PlaybackService.state.value) || PlaybackService.blendState.value.active ||
            service?.isWantingToPlay() == true || service?.exo?.isPlaying == true || PlaybackCommands.forwarder?.isActive == true
    }

    private fun level(manager: AudioManager): Float {
        val service = PlaybackCommands.handoffService()
        return StereoSignal.level(
            manager.isStreamMute(AudioManager.STREAM_MUSIC) || manager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0,
            service?.exo?.volume ?: 1f, service?.externalVolume ?: 1f,
        )
    }

    suspend fun play(context: Context, side: (StereoSignal.Side) -> Unit): StereoSignal.Result {
        if (!gate.tryLock()) return StereoSignal.Result.BUSY
        try {
            return withTimeout(3_500L) {
                val manager = context.getSystemService(AudioManager::class.java)
                val rate = if (manager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) == "44100") 44_100 else 48_000
                val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener { if (it < 0) cancel() }.build()
                withContext(Dispatchers.IO) {
                    val samples = StereoSignal.render(rate)
                    val track = AudioTrack.Builder().setAudioAttributes(attributes)
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                        .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * Float.SIZE_BYTES).build()
                    var focused = false
                    try {
                        check(track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) == samples.size)
                        withContext(Dispatchers.Main.immediate) playCheck@ {
                            if (busy() || manager.isMusicActive || manager.mode != AudioManager.MODE_NORMAL) {
                                return@playCheck StereoSignal.Result.BUSY
                            }
                            val gain = level(manager)
                            if (gain <= 0f) return@playCheck StereoSignal.Result.MUTED
                            focused = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                            if (!focused || busy() || manager.isMusicActive) return@playCheck StereoSignal.Result.BUSY
                            ensureActive()
                            check(track.setVolume(gain) == AudioTrack.SUCCESS)
                            side(StereoSignal.Side.LEFT)
                            track.play()
                            while (true) {
                                val frame = track.playbackHeadPosition
                                if (frame >= rate * 2) break
                                if (busy()) return@playCheck StereoSignal.Result.BUSY
                                val current = level(manager)
                                if (current <= 0f) return@playCheck StereoSignal.Result.MUTED
                                check(track.setVolume(minOf(gain, current)) == AudioTrack.SUCCESS)
                                side(StereoSignal.side(frame, rate))
                                delay(40)
                            }
                            StereoSignal.Result.COMPLETE
                        }
                    } finally {
                        try {
                            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
                        } finally {
                            try { track.release() } finally { if (focused) manager.abandonAudioFocusRequest(focus) }
                        }
                    }
                }
            }
        } finally {
            gate.unlock()
        }
    }
}
