package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.BlendMix
import com.folzy.sonar.core.blend.TransitionPlan
import kotlin.math.ceil
import kotlin.math.floor

/** Положения в долях от исходного выхода A, как в lanes.ts. */
internal data class ClipMarkers(val start: Double, val end: Double, val swap: Double)

internal class ClipEdit private constructor(
    val plan: TransitionPlan, val a: BlendAnalysis, val b: BlendAnalysis,
) {
    val bass = plan.kind == BlendKind.BASS
    val beat = 60_000.0 / a.bpm
    val original = ClipMarkers(0.0, plan.bars * 4.0, (plan.bassSwapBar ?: plan.bars / 2.0) * 4)
    private val earliest = maxOf(-8.0, ceil((12_000 * plan.tempoA / a.bpm - plan.outMs) / beat))
    private val latest = minOf(original.end + 8, floor((a.durationMs - plan.outMs) / beat))

    fun bounds(d: ClipMarkers, index: Int): ClosedFloatingPointRange<Double> = when (index) {
        0 -> earliest..minOf(8.0, d.end - 4, if (bass) d.swap - 1 else Double.POSITIVE_INFINITY)
        1 -> maxOf(original.end - 8, d.start + 4, if (bass) d.swap + 1 else 0.0)..latest
        else -> (d.start + 1)..(d.end - 1)
    }

    fun renderPlan(d: ClipMarkers): TransitionClip {
        require(listOf(d.start, d.end, d.swap).all { it.isFinite() && it * 64 % 1.0 == 0.0 })
        require(d.start in bounds(d, 0) && d.end in bounds(d, 1))
        require(if (bass) d.swap in bounds(d, 2) else d.swap == original.swap)
        val n = (d.end - d.start) / 4
        val end = plan.outMs + d.end * beat
        val edited = plan.copy(outMs = plan.outMs + d.start * beat, endAMs = end,
            cutOutMs = maxOf(0.0, plan.endAMs + plan.cutOutMs - end),
            bassSwapBar = if (bass) (d.swap - d.start) / 4 else null,
            phraseEndBar = plan.phraseEndBar?.let { (it - d.start / 4).takeIf { v -> v > 0 && v < n } },
            highTrimA = plan.highTrimA.takeIf { d.start == 0.0 && d.end == original.end },
            highTrimB = plan.highTrimB.takeIf { d.start == 0.0 && d.end == original.end })
        val curves = BlendMix.previewCurves(edited, TransitionClip.RATE / 2.0, n)
        val clip = TransitionClip(edited, a, b, curves, n)
        require(clip.points.last().secondMs <= b.durationMs + 0.1)
        return clip
    }

    companion object {
        fun create(p: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis): ClipEdit? {
            if (!a.gridStable || !b.gridStable || p.inAtBar != 0 || p.bars !in 2..32 ||
                p.kind !in setOf(BlendKind.BASS, BlendKind.SMOOTH, BlendKind.FILTER) ||
                !listOf(a.bpm, b.bpm, p.tempoA, p.tempoB, p.beatRatio).all { it.isFinite() && it > 0 }) return null
            val edit = ClipEdit(p, a, b)
            return edit.takeIf { runCatching { it.renderPlan(it.original) }.isSuccess }
        }
    }
}
