package com.folzy.sonar.playback.blend

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.core.blend.BlendDeckAutomation
import com.folzy.sonar.core.blend.BlendRamp
import com.folzy.sonar.core.blend.DeckParam
import com.folzy.sonar.core.blend.DeckValues
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

// Цепочка дека на синусах: ФНЧ гасит высокое и пропускает низкое, ФВЧ — наоборот, рампа громкости идёт по прямой
// по времени, эхо отвечает через заданную задержку, сдвиг тона поднимает частоту, процессор считает время файла.
@UnstableApi
class BlendDeckDspTest {
    private val sr = 48_000.0
    private val block = 480

    private fun core(): BlendDspCore = BlendDspCore().also { it.prepare(sr, 1) }

    private fun sine(frequency: Double, frames: Int): FloatArray =
        FloatArray(frames) { sin(2 * PI * frequency * it / sr).toFloat() }

    /** Прогнать сигнал блоками, как звуковой поток; нет обработки — вход как есть. */
    private fun run(core: BlendDspCore, input: FloatArray): FloatArray {
        val out = input.copyOf()
        var at = 0
        while (at < input.size) {
            val n = minOf(block, input.size - at)
            if (core.beginBlock(n)) {
                val part = out.copyOfRange(at, at + n)
                core.processBlock(part, n)
                part.copyInto(out, at)
            }
            at += n
        }
        return out
    }

    private fun rms(samples: FloatArray, from: Int): Double {
        var sum = 0.0
        for (i in from until samples.size) sum += samples[i].toDouble() * samples[i]
        return sqrt(sum / (samples.size - from))
    }

    private fun rest(vararg changes: Pair<DeckParam, Double>): DeckValues =
        changes.fold(BlendDeckAutomation.REST) { v, (p, x) -> v.with(p, x) }

    @Test
    fun `low pass cuts high tone and keeps low tone`() {
        val low = core().also { it.ramp(BlendRamp.values(rest(DeckParam.LP_HZ to 500.0), 0.0)) }
        val high = core().also { it.ramp(BlendRamp.values(rest(DeckParam.LP_HZ to 500.0), 0.0)) }
        val passed = rms(run(low, sine(100.0, 24_000)), 12_000)
        val cut = rms(run(high, sine(8_000.0, 24_000)), 12_000)
        assertTrue(passed > 0.65, "низкий тон ослаб: $passed")
        assertTrue(cut < 0.01, "высокий тон не погашен: $cut")
    }

    @Test
    fun `high pass cuts low tone and keeps high tone`() {
        val low = core().also { it.ramp(BlendRamp.values(rest(DeckParam.HP_HZ to 2_000.0), 0.0)) }
        val high = core().also { it.ramp(BlendRamp.values(rest(DeckParam.HP_HZ to 2_000.0), 0.0)) }
        val cut = rms(run(low, sine(100.0, 24_000)), 12_000)
        val passed = rms(run(high, sine(8_000.0, 24_000)), 12_000)
        assertTrue(cut < 0.01, "низкий тон не погашен: $cut")
        assertTrue(passed > 0.65, "высокий тон ослаб: $passed")
    }

    @Test
    fun `idle chain passes the block untouched`() {
        val input = sine(440.0, 4_800)
        val out = run(core(), input)
        assertTrue(input.indices.all { input[it] == out[it] })
    }

    @Test
    fun `gain ramp is linear in time`() {
        val core = core().also { it.ramp(BlendRamp.gain(0.0, 1.0)) }
        val out = run(core, FloatArray(48_000) { 1f })
        // громкость 1 → 0 за секунду: на четверти — 0.75, на половине — 0.5, в конце — 0
        assertEquals(0.75, out[12_000].toDouble(), 0.02)
        assertEquals(0.5, out[24_000].toDouble(), 0.02)
        assertEquals(0.25, out[36_000].toDouble(), 0.02)
        assertEquals(0.0, out[47_999].toDouble(), 0.02)
        for (i in 1 until out.size) assertTrue(out[i] <= out[i - 1] + 1e-6f, "громкость не должна расти на $i")
    }

    @Test
    fun routeRateChangesPreserveEchoTime() {
        val core = core()
        core.start(null, 0.01)
        core.ramp(BlendRamp.values(rest(DeckParam.ECHO_SEND to 1.0), 0.0))
        for (rate in listOf(48000, 44100, 16000, 48000)) {
            core.prepare(rate.toDouble(), 1)
            val y = run(core, FloatArray(512).also { it[0] = 1f })
            assertEquals(rate / 100, (1..y.lastIndex).firstOrNull { y[it] > 0.5f })
            core.unprepare()
        }
    }

    @Test
    fun shortFinalBlocksKeepTheSlopeOfTheRamp() {
        val core = core().also { it.ramp(BlendRamp.gain(0.0, 0.1)) }
        val y = run(core, FloatArray(4800) { 1f })
        for (i in 481..y.lastIndex) assertTrue(y[i-1] - y[i] <= 1.002f / 4800, "скачок на $i")
    }

    @Test
    fun `echo answers after the delay`() {
        val core = core().also {
            it.start(null, 0.1)
            it.ramp(BlendRamp.values(rest(DeckParam.ECHO_SEND to 1.0), 0.0))
        }
        val impulse = FloatArray(9_600).also { it[0] = 1f }
        val out = run(core, impulse)
        val delay = (0.1 * sr).toInt()
        assertEquals(1.0, out[0].toDouble(), 1e-4)
        assertEquals(1.0, out[delay].toDouble(), 1e-4)
        assertEquals(0.0, out[delay / 2].toDouble(), 1e-4)
        // обратной связи нет — второго отклика не будет
        assertEquals(0.0, out[delay * 2 - 1].toDouble(), 1e-4)
    }

    @Test
    fun cancelStopsPendingEchoWithoutMutingTheDeck() {
        val core = core().also {
            it.start(null, 0.1)
            it.ramp(BlendRamp.values(rest(DeckParam.ECHO_SEND to 1.0, DeckParam.FEEDBACK to 0.55), 0.0))
        }
        run(core, FloatArray(block).also { it[0] = 1f })
        core.ramp(BlendRamp.values(rest(), 0.025))
        val dry = FloatArray(9_600) { 0.125f }
        val out = run(core, dry)
        assertEquals(0.125, out[4800 - block].toDouble(), 1e-5)
        assertTrue((2400 until out.size).all { out[it] == dry[it] })
    }

    @Test
    fun `pitch shift moves the tone up an octave`() {
        val core = core().also { it.setShift(2.0) }
        val out = run(core, sine(1_000.0, 48_000))
        var crossings = 0
        for (i in 24_001 until out.size) if (out[i - 1] < 0 && out[i] >= 0) crossings++
        // за полсекунды 1 кГц даёт 500 переходов через ноль, октава вверх — около 1000
        assertTrue(crossings in 850..1150, "переходов через ноль: $crossings")
    }

    @Test
    fun `processor passes pcm through and counts file time from the anchor`() {
        val dsp = BlendDeckDsp()
        dsp.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        dsp.flush()
        dsp.anchor(1_000.0)
        val frames = 24_000
        val input = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until frames * 2) input.putShort((i % 200 - 100).toShort())
        input.flip()
        val copy = input.duplicate().order(ByteOrder.nativeOrder())
        dsp.queueInput(input)
        val out = dsp.getOutput()
        assertEquals(copy.remaining(), out.remaining())
        while (copy.hasRemaining()) assertEquals(copy.getShort(), out.getShort())
        assertEquals(1_500.0, dsp.positionMs, 0.5)
    }

    @Test
    fun `position is unknown before any audio`() {
        assertTrue(BlendDeckDsp().positionMs.isNaN())
    }

    @Test
    fun `filters reuse unchanged knobs and rebuild only moved ones`() {
        val before = rest(DeckParam.LOW to 3.0, DeckParam.LP_HZ to 4_000.0)
        val first = BlendDspMath.filters(before, sr)

        val same = BlendDspMath.filters(before.with(DeckParam.GAIN, 0.5), sr, first, before)
        assertTrue(same === first, "громкость в фильтры не входит — тот же набор")

        val moved = before.with(DeckParam.LOW, 6.0)
        val next = BlendDspMath.filters(moved, sr, first, before)
        assertTrue(next.lowPass === first.lowPass, "ФНЧ не двигали — тот же объект")
        val fresh = BlendDspMath.filters(moved, sr)
        assertEquals(fresh.low, next.low, "сдвинутая полка пересчитана как с нуля")
        assertEquals(fresh.lowPass, next.lowPass)
        assertEquals(null, next.mid)
    }
}
