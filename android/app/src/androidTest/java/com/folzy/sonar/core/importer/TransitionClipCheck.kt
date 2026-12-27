package com.folzy.sonar.core.importer

import android.content.Context
import com.folzy.sonar.core.blend.BLEND_ANALYSIS_VERSION
import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendBars
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.TransitionPlan
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendMix
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PrivateListening
import com.folzy.sonar.playback.blend.SetMap
import com.folzy.sonar.playback.blend.SetPairFiles
import com.folzy.sonar.playback.blend.setQueueOrigins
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
    val privacy = PrivateListening()
    val pairs = SetMap(privacy)
    val slots = setQueueOrigins(null, listOf(2, 0), null, privacy.mark()).setRows
    val tracks = listOf(Track("sc:441", "Left", "Studio"), Track("sc:442", "Right", "Studio"))
    val a = map(tracks[0].ref)
    val b = map(tracks[1].ref)
    val curves = BlendMix.curvesFor(plan, rate / 2.0)
    pairs.begin(slots.getValue(0))
    pairs.ended(slots[1])
    check(pairs.finished.value == null)
    pairs.accept(slots, tracks, 0, 1, BlendDone(a.ref, b.ref, plan.kind), plan, a, b, curves)
    pairs.ended(slots[1])
    check(pairs.finished.value == slots[0]?.session)
    val pairFiles = java.nio.file.Files.createTempDirectory(directory.toPath(), "set-map-").toFile()
    val saved = try {
        val files = SetPairFiles(pairFiles, "local", "demo")
        files.toggle(pairs.pairs.value.single(), true) { true }
        check(SetPairFiles(pairFiles, "local", null).list().isEmpty())
        SetPairFiles(pairFiles, "local", "demo").list().single()
    } finally {
        pairFiles.deleteRecursively()
    }
    val clip = TransitionClip(saved.plan, saved.from.analysis, saved.to.analysis, saved.curves)
    check(clip.points == TransitionClip(plan, a, b, curves).points)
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
        val output = launch { ClipOutput.play(context, pair) { true } }
        repeat(25) { pair.selected.set(it % 2); delay(50) }
        check(output.isActive)
        output.cancelAndJoin()
        val after = PlaybackService.state.value
        check(state.queue == after.queue && state.positionMs == after.positionMs && state.isPlaying == after.isPlaying)
        "G08 saved set pair 2→0, original curves, 12+15 stereo, frames=${clip.frames}, L=${peak(10,0)}, R=${peak(40,1)}, cancelled"
    } finally {
        file.delete()
    }
}
