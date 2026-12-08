package com.folzy.sonar.playback

import android.content.Context
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.folzy.sonar.playback.fx.Equalizer

/**
 * Звук плеера на стороне сервиса: эквалайзер в аудио-тракте и скорость с тоном в ExoPlayer. Состояние берётся из
 * [SoundState] (`SoundPrefs.state`); сервис зовёт [apply] на каждое изменение и после того, как поставил новый трек.
 * Скорость и тон — `PlaybackParameters` (Sonic в Media3 меняет их отдельно друг от друга), эквалайзер — свой
 * `AudioProcessor` перед Sonic.
 */
@UnstableApi
internal class SoundFx {
    val equalizer = Equalizer()

    /** Фабрика рендереров с нашим эквалайзером в `DefaultAudioSink` (https://developer.android.com/media/media3/exoplayer/customization). */
    fun renderersFactory(context: Context): RenderersFactory = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(equalizer))
                .build()
    }

    fun apply(exo: ExoPlayer, state: SoundState) {
        equalizer.setGains(state.eqGains)
        equalizer.setEnabled(state.eqEnabled)
        val (speed, pitch) = SoundMath.playbackParams(state.rate, state.pitch, state.pitchLinked)
        val current = exo.playbackParameters
        if (current.speed != speed || current.pitch != pitch) exo.playbackParameters = PlaybackParameters(speed, pitch)
    }
}
