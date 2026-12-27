package com.folzy.sonar.core.importer

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.SoundFx
import com.folzy.sonar.playback.fx.StereoSignal
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.playback.SoundState
import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.playback.fx.Equalizer
import com.folzy.sonar.playback.fx.HeadphoneFilter
import com.folzy.sonar.playback.fx.HeadphoneProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

/** Прямой прогон Media3 в Android Runtime, без микрофона и системных эффектов. */
@UnstableApi
internal suspend fun checkEqEffects(context: Context): String {
    val profile = HeadphoneProfile("123456789abc", "Studio", "Synthetic", preamp = -9.0,
        filters = listOf(HeadphoneFilter("PK", 1000.0, 1.0, 6.0)))
    var largestError = 0.0
    var peak = 0.0
    var tail = 0.0
    var steps = 0
    var overload = 0
    val bands = mutableListOf<Int>()
    for (rate in listOf(32000, 44100, 48000)) {
        val eq = Equalizer()
        val sound = SoundState(headphones = profile, eqEnabled = false)
        eq.configureCurve(sound)
        eq.configure(AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
        eq.flush(StreamMetadata.DEFAULT)
        check(eq.supportedChannels == 2)
        bands += EqMath.filters(List(12) { 3.0 }, rate.toDouble()).count { !it.isIdentity }
        val frames = rate / 5
        val input = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        fun run(level: Int, impulse: Boolean = false): Pair<Double, Long> {
            input.clear()
            repeat(frames) { i ->
                val x = if (impulse) (if (i == 0) level else 0)
                    else (level * sin(2 * PI * 1000 * i / rate)).toInt()
                input.putShort(x.toShort()).putShort((x / 2).toShort())
            }
            input.flip()
            eq.queueInput(input)
            val out = eq.output.order(ByteOrder.nativeOrder())
            check(out.remaining() == frames * 4)
            var power = 0.0
            var checksum = 7L
            repeat(frames) { i ->
                val l = out.short.toInt()
                val r = out.short.toInt()
                val amplitude = maxOf(abs(l), abs(r))
                if (amplitude >= 32767) overload++
                else if (level < 32000) peak = maxOf(peak, amplitude / 32768.0)
                if (i >= frames / 2) power += l.toDouble() * l
                checksum = checksum * 31 + l + 17L * r
            }
            return power to checksum
        }
        val db = 10 * log10(run(8000).first / (8000.0 * 8000 * frames / 4))
        largestError = maxOf(largestError, abs(db + 3.0))
        val outputs = mutableSetOf<Long>()
        for (step in 0..16) {
            eq.configureCurve(sound.copy(space = step))
            check(outputs.add(run(8000).second))
            steps++
        }
        eq.configureCurve(SoundState(reverb = .75))
        eq.flush(StreamMetadata.DEFAULT)
        val echo = run(16000, impulse = true).first
        check(echo > 0)
        tail = maxOf(tail, echo)
        eq.flush(StreamMetadata.DEFAULT)
        check(run(0).first == 0.0)
        check(overload == 0)
        eq.configureCurve(SoundState(eqGains = List(12) { 9.0 }, headphones = profile, space = 16))
        eq.flush(StreamMetadata.DEFAULT)
        run(32000)
        check(overload > 0)
        overload = 0
        eq.configure(AudioFormat(rate, 1, C.ENCODING_PCM_FLOAT))
        check(eq.supportedChannels == 1)
        check(eq.configure(AudioFormat(rate, 2, C.ENCODING_PCM_24BIT)) == AudioFormat.NOT_SET)
        check(eq.supportedChannels == 0)
        eq.reset()
    }
    val metrics = String.format(Locale.ROOT, "AND-06 bands=%s stages=%d profileDelta=%.5fdB peak=%.5f tail=%.0f overload=bounded",
        bands.joinToString("/"), steps, largestError, peak, tail)
    android.util.Log.i("StudioEq", metrics)
    check(bands == listOf(10, 12, 12) && largestError < .02 && peak < .99 && tail > 0)
    return metrics + " " + checkLiveEffects(context, profile)
}

/** Отдельный ExoPlayer и временный PCM. Профиль, громкость и очередь приложения не меняются. */
@UnstableApi
private suspend fun checkLiveEffects(context: Context, profile: HeadphoneProfile): String {
    val rate = 48000
    val samples = StereoSignal.render(rate)
    val size = 4 * samples.size * 2
    val data = ByteBuffer.allocate(size + 44).order(ByteOrder.LITTLE_ENDIAN)
    data.put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray()).putInt(16)
        .putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
        .put("data".toByteArray()).putInt(size)
    repeat(4) { for (x in samples) data.putShort((x * 32767).toInt().toShort()) }
    val file = File.createTempFile("studio-effects-", ".wav", context.cacheDir)
    try {
        file.writeBytes(data.array())
        return withContext(Dispatchers.Main) {
            check(!StereoSignal.busy(PlaybackService.state.value))
            val fx = SoundFx()
            val player = ExoPlayer.Builder(context, fx.renderersFactory(context)).build()
            try {
                val state = SoundState(headphones = profile, reverb = .2, eqHeadroom = true,
                    eqGains = EqMath.presets.single { it.name == "Вокал" }.gains)
                fx.apply(player, state)
                player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                player.prepare()
                player.play()
                withTimeout(10_000) {
                    while (!player.isPlaying || player.currentPosition < 150) {
                        player.playerError?.let { throw it }
                        delay(50)
                    }
                }
                check(fx.equalizer.supportedChannels == 2 && fx.equalizer.isProcessing)
                val from = player.currentPosition
                var last = from
                for (step in 0..16) {
                    fx.applyEqualizer(state.copy(space = step, headphoneOn = step % 2 == 0))
                    delay(100)
                    check(player.isPlaying && player.currentPosition >= last && player.playerError == null)
                    last = player.currentPosition
                }
                check(last - from >= 1100)
                "Exo stereo $from→$last ms"
            } finally {
                player.release()
                fx.route.close()
            }
        }
    } finally {
        file.delete()
    }
}
