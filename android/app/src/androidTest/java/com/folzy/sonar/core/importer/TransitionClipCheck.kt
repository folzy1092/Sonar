package com.folzy.sonar.core.importer

import android.content.Context
import com.folzy.sonar.core.blend.BLEND_ANALYSIS_VERSION
import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendBars
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.TransitionPlan
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.blend.ClipOutput
import com.folzy.sonar.playback.blend.ClipComparison
import com.folzy.sonar.playback.blend.MediaCodecBlendDecoder
import com.folzy.sonar.playback.blend.TransitionClip
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Раздельные тестовые сигналы на изолированном эмуляторе, без обращения к провайдерам. */
internal suspend fun checkTransitionClip(context: Context, directory: File): String = coroutineScope {
    val rate = TransitionClip.RATE
    fun map(ref: String) = BlendAnalysis(
        version = BLEND_ANALYSIS_VERSION, ref = ref, durationMs = 40000.0, startMs = 0.0, endMs = 40000.0,
        bpm = 128.0, bpmConf = 1.0, beatMs = 468.75, firstBeatMs = 0.0, downbeat = 0,
        gridStable = true, key = null, keyConf = 0.0, loudness = -14.0,
        bars = BlendBars(emptyList(), emptyList(), emptyList(), emptyList(), kicks = emptyList()), phrases = emptyList(),
    )
    val plan = TransitionPlan(BlendKind.BASS, true, 8, 14000.0, 29000.0, 0.0, 0, 128.0, 128.0,
        1.0, 0.0, 0.0, 0.0, 0.0, 1.0, emptyMap(), bassSwapBar = 5.375)
    val clip = TransitionClip(plan, map("a"), map("b"))
    val state = PlaybackService.state.value
    val pcm = FloatArray(clip.frames * 2)
    val file = File.createTempFile("test-pair", ".wav", directory)
    try {
        for (side in 0..1) {
            val size = 40 * rate * 4
            val wav = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            wav.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(2).putInt(rate).putInt(4 * rate).putShort(4).putShort(16)
                .put("data".toByteArray()).putInt(size)
            repeat(40 * rate) { i ->
                val y = (6400 * sin(i * .12)).toInt().toShort()
                wav.putShort(if (side == 0) y else 0).putShort(if (side == 1) y else 0)
            }
            file.writeBytes(wav.array())
            MediaCodecBlendDecoder().readClip(file, clip.Deck(side == 0, pcm))
        }
        clip.finish(pcm)
        fun peak(sec: Int, ch: Int) = (sec * rate until (sec + 1) * rate).maxOf { abs(pcm[it*2+ch]) }
        check(peak(10, 0) > 0.14 && peak(10, 1) == 0f)
        check(peak(40, 1) > 0.14 && peak(40, 0) == 0f)
        val pair = ClipComparison(pcm, FloatArray(pcm.size) { pcm[it] * 0.6f })
        val output = launch { ClipOutput.play(context, pair) }
        repeat(25) { pair.selected.set(it % 2); delay(50) }
        check(output.isActive)
        output.cancelAndJoin()
        val after = PlaybackService.state.value
        check(state.queue == after.queue && state.positionMs == after.positionMs && state.isPlaying == after.isPlaying)
        "12+15 stereo, frames=${clip.frames}, L=${peak(10,0)}, R=${peak(40,1)}, cancelled"
    } finally {
        file.delete()
    }
}
