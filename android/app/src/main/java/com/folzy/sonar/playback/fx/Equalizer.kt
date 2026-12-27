package com.folzy.sonar.playback.fx

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow

// Эквалайзер как `AudioProcessor` Media3: 12 полос (`EqMath`), на каждую включённую — свой biquad на канал.
// Документация: https://developer.android.com/media/media3/exoplayer/customization#custom-audio-processors —
// процессор подключается через `DefaultAudioSink.Builder.setAudioProcessors` (см. `SoundFx.renderersFactory`).
// **Формулы и кривая — менять во всех местах: ПК, iOS `PlayerDSP.swift`, Android (`EqMath`).**
//
// Потоки: `setGains` / `setEnabled` зовут с главного, `queueInput` и `onConfigure` идут на потоке воспроизведения.
// Коэффициенты считаются вне звукового потока и приходят одним неизменяемым [Plan] через `@Volatile`; в `queueInput`
// ничего не создаётся (кроме буфера Media3, который он растит сам, когда блок стал больше).

@UnstableApi
class Equalizer : BaseAudioProcessor() {
    /** Готовая обработка: какие полосы работают и их коэффициенты (по 5 на полосу: b0 b1 b2 a1 a2). */
    private class Plan(val bands: IntArray, val coefficients: FloatArray, val preamp: Float = 1f) {
        val isProcessing: Boolean get() = bands.isNotEmpty()

        companion object {
            val OFF = Plan(IntArray(0), FloatArray(0))
        }
    }

    private val lock = Any()
    private var gains: List<Double> = EqMath.flat
    private var enabled = true
    private var sampleRate = 0
    private var compensate = false
    private var monitor: EqMonitor? = null
    private var profile: HeadphoneProfile? = null
    private var space = 0
    private var reverb = 0.0
    private var processor: EffectProcessor? = null
    @Volatile private var effects: SoundEffects? = null
    @Volatile var supportedChannels: Int = 0
        private set
    @Volatile private var audition: EqAudition? = null

    internal fun audition(value: EqAudition?) {
        audition?.ended = true
        audition = value
    }

    internal fun configureCurve(state: com.folzy.sonar.playback.SoundState) {
        synchronized(lock) {
            val correction = state.headphones.takeIf { state.headphoneOn }
            if (space != state.space || reverb != state.reverb || profile != correction) {
                audition(null)
                profile = correction
                space = state.space
                reverb = state.reverb
                rebuildEffects()
            }
            if (gains == state.eqGains && enabled == state.eqEnabled && compensate == state.compensateEq) return
            audition(null)
            gains = EqMath.normalize(state.eqGains)
            enabled = state.eqEnabled
            compensate = state.compensateEq
            rebuild()
        }
    }

    @Volatile
    private var plan = Plan.OFF

    // память фильтров: [канал][полоса][x1 x2 y1 y2]
    private var memory = FloatArray(0)
    // 12 мс как в AudioTap.swift. Старый и новый наборы фильтров читают одни и те же кадры.
    private var history = FloatArray(0)
    private var applied: Plan? = null
    private var fading: Plan? = null
    private var remaining = 0
    private var fadeFrames = 1
    private var channels = 0
    private var isFloat = false

    /** Кривая (12 чисел, ±12 дБ). Остальное — как в `EqMath.normalize`. */
    fun setGains(newGains: List<Double>) {
        synchronized(lock) {
            gains = EqMath.normalize(newGains)
            rebuild()
        }
    }

    fun setEnabled(on: Boolean) {
        synchronized(lock) {
            enabled = on
            rebuild()
        }
    }

    /** Звук сейчас правится: включён, кривая не плоская, формат понятен. Иначе блоки идут насквозь. */
    val isProcessing: Boolean get() = super.isActive() && plan.isProcessing

    // Media3 читает `isActive` только при настройке и сбросе потока — переключатель посреди трека не успел бы сработать.
    // Поэтому процессор «активен» для любого понятного формата, а плоскую кривую пропускает копированием блока.
    override fun isActive(): Boolean = super.isActive()

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        supportedChannels = 0
        val encoding = inputAudioFormat.encoding
        if (inputAudioFormat.channelCount !in 1..32 || inputAudioFormat.sampleRate <= 0) return AudioFormat.NOT_SET
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) return AudioFormat.NOT_SET
        isFloat = encoding == C.ENCODING_PCM_FLOAT
        channels = inputAudioFormat.channelCount
        monitor = EqMonitor(inputAudioFormat.sampleRate, channels)
        memory = FloatArray(channels * EqMath.BANDS * MEMORY_PER_BAND)
        history = FloatArray(memory.size)
        fadeFrames = maxOf(1, (inputAudioFormat.sampleRate * .012).toInt())
        synchronized(lock) {
            sampleRate = inputAudioFormat.sampleRate
            processor = if (channels in 1..2 && sampleRate in 8000..192000) {
                supportedChannels = channels
                EffectProcessor(sampleRate, channels)
            } else null
            rebuildEffects()
            rebuild()
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        memory.fill(0f)
        applied = null
        fading = null
        remaining = 0
        monitor?.reset()
        processor?.reset()
    }

    override fun onReset() {
        memory = FloatArray(0)
        history = FloatArray(0)
        applied = null
        fading = null
        remaining = 0
        channels = 0
        monitor = null
        audition(null)
        synchronized(lock) {
            sampleRate = 0
            supportedChannels = 0
            processor = null
            effects = null
            plan = Plan.OFF
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val output = replaceOutputBuffer(size)
        val requested = plan
        val before = applied
        // Не рвём незаконченный переход быстрым движением слайдера. Берём последнюю кривую после него.
        if (before !== requested && fading == null) {
            if (before != null) {
                fading = before
                remaining = fadeFrames
                memory.copyInto(history)
                memory.fill(0f)
            }
            applied = requested
        }
        val current = applied ?: requested
        monitor?.begin(current.preamp, audition)
        val fx = processor
        val scene = effects
        if (fx != null && scene != null) fx.begin(scene)
        when {
            fx != null && fx.active -> processEffects(inputBuffer, output, current, fx)
            !current.isProcessing && fading == null && monitor?.settled != false -> output.put(inputBuffer)
            isFloat -> processFloat(inputBuffer, output, current)
            else -> processPcm16(inputBuffer, output, current)
        }
        monitor?.end()
        output.flip()
    }

    private fun rebuildEffects() {
        effects = if (supportedChannels > 0) SoundEffects.plan(sampleRate, channels, space, reverb, profile) else null
    }

    private fun processEffects(input: ByteBuffer, output: ByteBuffer, plan: Plan, fx: EffectProcessor) {
        val frame = channels * (if (isFloat) BYTES_FLOAT else BYTES_PCM16)
        while (input.remaining() >= frame) {
            val left = filter(fx.correct(read(input), 0), 0, plan)
            val right = if (channels == 2) filter(fx.correct(read(input), 1), 1, plan) else 0f
            fx.process(left, right)
            write(output, fx.left)
            if (channels == 2) write(output, fx.right)
        }
        // Не застревать на последнем неполном кадре повреждённой записи.
        if (input.hasRemaining()) output.put(input)
    }

    private fun read(input: ByteBuffer) = if (isFloat) input.getFloat() else input.getShort() * PCM16_SCALE

    private fun write(output: ByteBuffer, value: Float) {
        if (isFloat) output.putFloat(value)
        else output.putShort((value * PCM16_FULL).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
    }

    private fun processPcm16(input: ByteBuffer, output: ByteBuffer, plan: Plan) {
        var channel = 0
        while (input.remaining() >= BYTES_PCM16) {
            val y = filter(input.getShort().toFloat() * PCM16_SCALE, channel, plan)
            output.putShort((y * PCM16_FULL).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            if (++channel == channels) channel = 0
        }
    }

    private fun processFloat(input: ByteBuffer, output: ByteBuffer, plan: Plan) {
        var channel = 0
        while (input.remaining() >= BYTES_FLOAT) {
            output.putFloat(filter(input.getFloat(), channel, plan))
            if (++channel == channels) channel = 0
        }
    }

    /** Один отсчёт через все включённые полосы (Direct Form I). */
    private fun filter(sample: Float, channel: Int, plan: Plan): Float {
        var x = cascade(sample, channel, plan, memory)
        val prior = fading
        if (prior != null) {
            val previous = cascade(sample, channel, prior, history)
            x += (previous - x) * (remaining.toFloat() / fadeFrames)
            if (channel + 1 == channels && --remaining == 0) fading = null
        }
        return monitor?.sample(sample, x, channel) ?: x
    }

    private fun cascade(sample: Float, channel: Int, plan: Plan, memory: FloatArray): Float {
        var x = sample
        val bands = plan.bands
        val c = plan.coefficients
        for (k in bands.indices) {
            val m = (channel * EqMath.BANDS + bands[k]) * MEMORY_PER_BAND
            val o = k * COEFFICIENTS_PER_BAND
            val y = c[o] * x + c[o + 1] * memory[m] + c[o + 2] * memory[m + 1] - c[o + 3] * memory[m + 2] - c[o + 4] * memory[m + 3]
            memory[m + 1] = memory[m]
            memory[m] = x
            memory[m + 3] = memory[m + 2]
            // денормалы на тихих хвостах тормозят процессор — гасим их
            memory[m + 2] = if (abs(y) < DENORMAL) 0f else y
            x = y
        }
        return x
    }

    /** Собрать [Plan] под текущую кривую и частоту дискретизации. Под `lock`. */
    private fun rebuild() {
        if (!enabled || sampleRate <= 0 || EqMath.isFlat(gains)) {
            plan = Plan.OFF
            return
        }
        val filters = EqMath.filters(gains, sampleRate.toDouble())
        val bands = filters.indices.filter { !filters[it].isIdentity }.toIntArray()
        val coefficients = FloatArray(bands.size * COEFFICIENTS_PER_BAND)
        bands.forEachIndexed { k, band ->
            val f = filters[band]
            val o = k * COEFFICIENTS_PER_BAND
            coefficients[o] = f.b0.toFloat()
            coefficients[o + 1] = f.b1.toFloat()
            coefficients[o + 2] = f.b2.toFloat()
            coefficients[o + 3] = f.a1.toFloat()
            coefficients[o + 4] = f.a2.toFloat()
        }
        val gain = if (compensate) 10.0.pow(-EqCurve.response(gains, sampleRate).headroom / 20).toFloat() else 1f
        plan = Plan(bands, coefficients, gain)
    }

    private companion object {
        const val MEMORY_PER_BAND = 4
        const val COEFFICIENTS_PER_BAND = 5
        const val BYTES_PCM16 = 2
        const val BYTES_FLOAT = 4
        const val PCM16_FULL = 32768f
        const val PCM16_SCALE = 1f / PCM16_FULL
        const val DENORMAL = 1e-20f
    }
}
