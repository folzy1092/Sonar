package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendVocalTiming
import kotlin.math.ceil

/** X — время вывода обеих дек, не линейная доля файла. */
internal class ClipLanes(clip: TransitionClip, private val marks: ClipMarkers, bass: Boolean) {
    private val path = clip.points.subList(1, clip.points.lastIndex)
    private val span: Float = (path.last().frame - path.first().frame).toFloat()
    private fun x(p: TransitionClip.Point): Float = (p.frame - path.first().frame) / span
    private fun ms(p: TransitionClip.Point, left: Boolean) = if (left) p.firstMs else p.secondMs

    private fun fraction(at: Double, left: Boolean): Float {
        if (at <= ms(path.first(), left)) return 0f
        if (at >= ms(path.last(), left)) return 1f
        val found = path.binarySearch { ms(it, left).compareTo(at) }
        if (found >= 0) return x(path[found])
        val end = path[-found - 1]
        val start = path[-found - 2]
        val k = (at - ms(start, left)) / (ms(end, left) - ms(start, left))
        return x(start) + (x(end) - x(start)) * k.toFloat()
    }

    private fun beat(mark: Double): Float = fraction(path.first().firstMs +
        (path.last().firstMs - path.first().firstMs) * (mark - marks.start) / (marks.end - marks.start), true)
    val bars = (ceil(marks.start / 4).toInt()..(marks.end / 4).toInt()).map { beat(4.0 * it) }
    val swap = if (bass) beat(marks.swap) else null
    val seconds = span / TransitionClip.RATE
    val first: List<Pair<Float, Float>> = path.map { x(it) to clip.first.values(it.firstMs).gain.toFloat() }
    val second: List<Pair<Float, Float>> = path.map { x(it) to clip.second.values(it.secondMs).gain.toFloat() }
    val peak = maxOf(1f, first.maxOf { it.second }, second.maxOf { it.second })

    fun intervals(timing: BlendVocalTiming?, left: Boolean) = timing?.spans?.mapNotNull {
        if (!it.startMs.isFinite() || !it.endMs.isFinite()) return@mapNotNull null
        val start = fraction(it.startMs, left)
        val end = fraction(it.endMs, left)
        if (end > start) start to end else null
    }
}
