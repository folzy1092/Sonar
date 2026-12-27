package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendBarMap
import com.folzy.sonar.core.blend.BlendController
import com.folzy.sonar.core.blend.BlendDeckProgram
import com.folzy.sonar.core.blend.BlendMix
import com.folzy.sonar.core.blend.BlendSide
import com.folzy.sonar.core.blend.TransitionPlan
import com.folzy.sonar.playback.BlendRateReturn
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Независимые часы пробы. Шаг 1/64 такта, на синхронном переходе — удержание темпа A как в BlendController. */
internal class TransitionClip(
    plan: TransitionPlan, a: BlendAnalysis, b: BlendAnalysis,
    private val curves: com.folzy.sonar.core.blend.BlendCurves = BlendMix.curvesFor(plan, RATE / 2.0),
) {
    companion object {
        const val RATE = 24_000
        const val BEFORE = 12
        const val AFTER = 15
    }

    private val gain = 10.0.pow(plan.gainDb / 20)
    val first = BlendDeckProgram(curves, BlendSide.A, gain, BlendBarMap.a(plan, a))
    val second = BlendDeckProgram(curves, BlendSide.B, gain, BlendBarMap.b(plan, b))
    data class Point(val frame: Int, val firstMs: Double, val secondMs: Double)
    val points: List<Point>
    /** Последняя точка огибающих. За ней 15 секунд отдельного проигрывания B. */
    val lastBarIndex: Int
    val cue: Int
    val frames: Int

    init {
        require(a.bpm > 0 && b.bpm > 0 && plan.inMs >= 0 && plan.inAtBar >= 0 &&
            plan.inAtBar <= curves.endBar && curves.endBar in 0.0..128.0)
        val rateA = plan.tempoA / a.bpm
        val targetB = plan.tempoB / b.bpm
        val rateB = BlendController.heldTempo(plan)?.let { it * plan.beatRatio / b.bpm } ?: targetB
        require(listOf(rateA, rateB, targetB).all { it.isFinite() && it > 0 })
        var bar = 0.0
        var seconds = BEFORE.toDouble()
        var firstMs = plan.outMs
        var secondMs = plan.inMs
        val start = firstMs - seconds * 1000 * rateA
        require(start >= 0)
        val path = mutableListOf(Point(0, start, secondMs), Point(BEFORE * RATE, firstMs, secondMs))
        while (bar < curves.endBar) {
            val next = min(bar + 1.0 / 64, curves.endBar)
            val dt = (next - bar) * 240 / plan.tempoA
            require(dt > 0 && seconds + dt + AFTER <= 150)
            firstMs += dt * 1000 * rateA
            if (bar >= plan.inAtBar) secondMs += dt * 1000 * rateB
            seconds += dt
            path += Point((seconds * RATE).roundToInt(), firstMs, secondMs)
            bar = next
        }
        cue = path[1 + plan.inAtBar * 64].frame
        lastBarIndex = path.lastIndex
        val end = path.last().frame
        frames = end + AFTER * RATE
        if (rateB == targetB) {
            path += Point(frames, firstMs, secondMs + AFTER * 1000 * rateB)
        } else {
            // Не переносим временный коэффициент на весь хвост. Как у сервиса, пока уходит
            // сдвиг тона, скорость не трогаем. Затем используем те же часы и шаги возврата.
            val settle = if (plan.shift == 0.0) 0.0 else BlendController.SHIFT_SETTLE_BARS * 240 / plan.tempoB
            val glide = BlendRateReturn().apply { begin(rateB, 0.0) }
            var speed = rateB
            val duration = AFTER * 1000L
            var ms = 0L
            while (ms < duration) {
                val step = min(BlendRateReturn.STEP_MS, duration - ms)
                secondMs += step * speed
                ms += step
                path += Point(end + (ms * RATE / 1000).toInt(), firstMs, secondMs)
                val now = ms / 1000.0
                glide.step(now, targetB, quiet = now >= settle, playing = true)?.let { speed = it }
            }
        }
        points = path
    }
    private val endA = plan.endAMs

    /** Получает стерео порциями из MediaCodec, в памяти только итоговая проба. */
    inner class Deck(private val isFirst: Boolean, private val output: FloatArray) {
        private val program = if (isFirst) first else second
        val startMs = if (isFirst) points.first().firstMs else points.first().secondMs
        val decodeFromUs = ((startMs - 500.0).coerceAtLeast(0.0) * 1000).toLong()
        private val stop = if (isFirst) points[lastBarIndex].frame else frames
        private var frame = if (isFirst) 0 else cue
        private var index = if (isFirst) 0 else points.indexOfFirst { it.frame == cue }
        private var previousTime = Double.NaN
        private var previousLeft = 0f
        private var previousRight = 0f
        private val core = BlendDspCore()
        private var sampleRate = 0
        private fun Point.time() = if (isFirst) firstMs else secondMs
        private fun time(): Double {
            while (index + 1 < points.lastIndex && frame >= points[index + 1].frame) index++
            val p = points[index]
            val q = points[index + 1]
            return p.time() + (q.time() - p.time()) * (frame - p.frame) / (q.frame - p.frame)
        }

        fun append(samples: FloatArray, rate: Int, millis: Double): Boolean {
            if (sampleRate == 0) {
                require(rate in 8000..192000)
                sampleRate = rate
                core.prepare(rate.toDouble(), 2)
                core.start(program, curves.echoDelaySec)
            }
            require(rate == sampleRate)
            core.anchor(millis)
            if (core.beginBlock(samples.size / 2)) core.processBlock(samples, samples.size / 2)
            for (i in samples.indices step 2) {
                val ms = millis + i * 500.0 / rate
                val l = samples[i]
                val r = samples[i+1]
                if (previousTime.isNaN()) {
                    require(ms <= startMs + 2)
                    previousTime = ms
                    previousLeft = l
                    previousRight = r
                }
                while (frame < stop && time() <= ms) {
                    val t = if (ms <= previousTime) 1f else ((time() - previousTime) / (ms - previousTime)).coerceIn(0.0, 1.0).toFloat()
                    output[frame * 2] += previousLeft + t * (l - previousLeft)
                    output[frame * 2 + 1] += previousRight + t * (r - previousRight)
                    frame++
                }
                if (frame == stop) return true
                previousTime = ms
                previousLeft = l
                previousRight = r
            }
            return false
        }

        fun finish() {
            core.unprepare()
            require(frame >= stop - RATE / 100 || (isFirst && previousTime + 2 >= endA))
        }
    }

    fun finish(out: FloatArray) {
        // Один коэффициент на оба канала и обе стороны, плавные края по 8 мс.
        val peak = out.maxOf { kotlin.math.abs(it) }
        require(peak.isFinite() && peak > 0f)
        val gain = min(1f, .98f / peak)
        for (i in 0 until frames) {
            val fade = min(1f, min(i, frames - 1 - i) / (RATE * .008f))
            out[2*i] *= fade * gain
            out[2*i+1] *= fade * gain
        }
    }
}
