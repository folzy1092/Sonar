package com.folzy.sonar.playback

import android.content.Context
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.folzy.sonar.playback.blend.BlendDeckDsp
import com.folzy.sonar.playback.fx.Equalizer

/**
 * Звук плеера на стороне сервиса: эквалайзер в аудио-тракте и скорость с тоном в ExoPlayer. Состояние берётся из
 * [SoundState] (`SoundPrefs.state`); сервис зовёт [apply] на каждое изменение и после того, как поставил новый трек.
 * Скорость и тон — `PlaybackParameters` (Sonic в Media3 меняет их отдельно друг от друга), эквалайзер — свой
 * `AudioProcessor` перед Sonic. У каждого дека (их два, `ServiceDecks`) свой экземпляр: свой эквалайзер и свой [dsp]
 * сведения (фильтры, эхо, сдвиг тона; в простое пропускает звук как есть).
 */
@UnstableApi
internal class SoundFx {
    val route = EqAudioRoute()
    val equalizer = Equalizer()
    val dsp = BlendDeckDsp()

    /** Фабрика рендереров с нашим эквалайзером в `DefaultAudioSink` (https://developer.android.com/media/media3/exoplayer/customization). */
    fun renderersFactory(context: Context): RenderersFactory = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackProvider(route.provider)
                .setAudioProcessors(arrayOf(dsp, equalizer))
                .build()
    }

    /** Только эквалайзер, без изменения скорости и тона. */
    fun applyEqualizer(state: SoundState) {
        equalizer.setGains(state.eqGains)
        equalizer.setEnabled(state.eqEnabled)
    }

    fun apply(exo: ExoPlayer, state: SoundState) {
        applyEqualizer(state)
        val (speed, pitch) = SoundMath.playbackParams(state.exactRate, state.pitch, state.pitchLinked)
        val current = exo.playbackParameters
        if (current.speed != speed || current.pitch != pitch) exo.playbackParameters = PlaybackParameters(speed, pitch)
    }
}
