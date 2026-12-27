package com.folzy.sonar.core.importer

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.playback.SoundState
import com.folzy.sonar.playback.fx.EqAudition
import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.playback.fx.Equalizer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Реальный процессор Media3, не генератор усилений. RMS — на установившейся части, стык проверяется отдельно. */
@UnstableApi
internal fun checkEqTones(): String {
    var worst = 0.0
    var edge = 0.0
    var peak = 0.0
    var checks = 0
    for (rate in listOf(44_100, 48_000)) for (compensate in listOf(false, true)) {
        val preset = EqMath.presets.single { it.name == "Вокал" }
        val state = SoundState(eqGains = preset.gains, eqHeadroom = compensate)
        val processor = Equalizer()
        processor.configureCurve(state)
        processor.configure(AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        val request = EqAudition()
        processor.audition(request)
        val block = rate / 100
        val input = ByteBuffer.allocateDirect(block * 4).order(ByteOrder.nativeOrder())
        var n = 0
        var last = 0.0
        var previous = 0.0
        fun run(change: Boolean = false): Double {
            input.clear()
            repeat(block) {
                val x = (sin(2 * PI * n++ * 1000 / rate + .73) * 12000).toInt().toShort()
                input.putShort(x).putShort(x)
            }
            input.flip()
            processor.queueInput(input)
            val out = processor.output.order(ByteOrder.nativeOrder())
            check(out.remaining() == block * 4)
            var sum = 0.0
            repeat(block) { frame ->
                val a = out.short
                check(a == out.short)
                val value = a / 32768.0
                if (change && frame == 0) {
                    // У синусоиды следующий отсчёт однозначно задан двумя предыдущими.
                    edge = maxOf(edge, abs(value - (2 * kotlin.math.cos(2 * PI * 1000 / rate) * last - previous)))
                }
                previous = last
                last = value
                peak = maxOf(peak, abs(value))
                sum += value * value
            }
            return sum / block
        }
        repeat(100) { run() }
        check(request.ready && !request.ended)
        val levels = (0..5).map { i ->
            request.dry = i % 2 == 1
            var sum = 0.0
            repeat(35) { j ->
                val power = run(j == 0)
                if (j >= 25) sum += power
            }
            sqrt(sum / 10)
        }
        check(levels.min() > .05)
        worst = maxOf(worst, 20 * log10(levels.max() / levels.min()))
        repeat(18) { i ->
            request.dry = i % 2 == 0
            repeat(8) { run(it == 0) }
        }
        processor.configureCurve(state.copy(eqGains = EqMath.presets.single { it.name == "Ночь" }.gains))
        check(request.ended)
        run(true)
        processor.reset()
        checks++
    }
    val metrics = String.format(Locale.ROOT, "Y01 tones=%d delta=%.5fdB edge=%.6f peak=%.5f", checks, worst, edge, peak)
    android.util.Log.i("StudioEq", metrics)
    check(worst < .1 && edge < .002 && peak < .99)
    return metrics
}
