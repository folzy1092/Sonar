package com.folzy.sonar.playback.blend

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.core.blend.BlendChain
import com.folzy.sonar.core.blend.BlendDeckAutomation
import com.folzy.sonar.core.blend.BlendDeckProgram
import com.folzy.sonar.core.blend.BlendMix
import com.folzy.sonar.core.blend.BlendRamp
import com.folzy.sonar.core.blend.DeckValues
import com.folzy.sonar.playback.fx.Biquad
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Цепочка дека сведения внутри аудио-тракта ExoPlayer (docs/BLEND.md §3, §13) — то же, что `deck-chain.ts` на ПК и
// `BlendDeckDSP.swift` на iPhone: громкость → изолятор (полки 180 Гц и 3200 Гц, колокол 1000 Гц) → ФВЧ → ФНЧ → эхо
// (задержка до 4 с, в обратной связи ФВЧ 300 Гц) → сдвиг тона. Значения — `BlendDeckAutomation` по времени файла,
// пересчёт раз в 64 кадра, громкость и смесь тона внутри куска — плавно. Без перехода — обход: блок копируется как есть.
// **Менять во всех местах: iOS `BlendDeckDSP.swift` / `SoundFX.swift` (PitchShifter), ПК `windows/src/player/blend/*`,
// формулы и константы.**
//
// Отличия от iPhone: тап AVFoundation → `AudioProcessor` Media3 (стоит перед Sonic, поэтому видит кадры файла в его
// собственной скорости); HLS тоже проходит через процессор, так что «только громкость» не нужна. Время файла процессору
// никто не отдаёт, он считает кадры сам: точка отсчёта приходит от дека (`anchor`) при загрузке и перемотке. Провал
// громкости перед перемоткой делает дек через `ExoPlayer.volume` — буфер AudioTrack, уже обработанный процессором,
// он бы не заглушил.
//
// Потоки: команды (`start`, `ramp`, `setShift`, `anchor`) зовёт главный поток и кладёт в ящик под замком; звуковой
// поток забирает ящик без ожидания (занят — в следующий блок). В `queueInput` аллокаций почти нет: растут только
// рабочие массивы под самый большой блок и коэффициенты при смене значений.

/** Набор фильтров дека на один момент: что включено и коэффициенты. */
internal class DeckFilters(
    val low: Biquad?,
    val mid: Biquad?,
    val high: Biquad?,
    val highPass: Biquad?,
    val lowPass: Biquad?,
)

/** Формулы фильтров цепочки без Android. */
internal object BlendDspMath {
    /** ФНЧ выше этой доли частоты дискретизации — обход (в покое он на Найквисте). */
    const val LP_BYPASS_SHARE = 0.45
    const val HP_BYPASS_HZ = BlendChain.HP_REST_HZ + 0.5

    /** ФВЧ второго порядка (RBJ), как `highpass` Web Audio. */
    fun highPass(frequency: Double, q: Double, sampleRate: Double): Biquad {
        val w0 = 2 * PI * frequency / sampleRate
        val cosw = cos(w0)
        val alpha = sin(w0) / (2 * q)
        val a0 = 1 + alpha
        return Biquad((1 + cosw) / 2 / a0, -(1 + cosw) / a0, (1 + cosw) / 2 / a0, -2 * cosw / a0, (1 - alpha) / a0)
    }

    /** ФНЧ второго порядка (RBJ), как `lowpass` Web Audio. */
    fun lowPass(frequency: Double, q: Double, sampleRate: Double): Biquad {
        val w0 = 2 * PI * frequency / sampleRate
        val cosw = cos(w0)
        val alpha = sin(w0) / (2 * q)
        val a0 = 1 + alpha
        return Biquad((1 - cosw) / 2 / a0, (1 - cosw) / a0, (1 - cosw) / 2 / a0, -2 * cosw / a0, (1 - alpha) / a0)
    }

    /**
     * Фильтры под значения ручек; выключенная ручка — null (звук мимо неё). Звать на звуковом потоке каждые 64 кадра, пока
     * ручки движутся: если [previous] посчитан для [previousValues] на той же частоте дискретизации, фильтр, у которого
     * его ручки не изменились, берётся оттуда как есть (новых объектов не будет, когда не изменилось ничего).
     */
    fun filters(v: DeckValues, sampleRate: Double, previous: DeckFilters? = null, previousValues: DeckValues? = null): DeckFilters {
        fun iso(db: Double) = min(BlendChain.ISO_MAX_DB, max(BlendChain.ISO_MIN_DB, db))
        val old = if (previous != null && previousValues != null) previous else null
        val was = previousValues
        if (old != null && was != null && same(v, was)) return old
        return DeckFilters(
            low = if (old != null && was != null && v.low == was.low) {
                old.low
            } else if (v.low != 0.0) {
                Biquad.lowShelf(BlendChain.LOW_HZ, iso(v.low), sampleRate)
            } else {
                null
            },
            mid = if (old != null && was != null && v.mid == was.mid) {
                old.mid
            } else if (v.mid != 0.0) {
                Biquad.peaking(BlendChain.MID_HZ, iso(v.mid), BlendChain.MID_Q, sampleRate)
            } else {
                null
            },
            high = if (old != null && was != null && v.high == was.high) {
                old.high
            } else if (v.high != 0.0) {
                Biquad.highShelf(BlendChain.HIGH_HZ, iso(v.high), sampleRate)
            } else {
                null
            },
            highPass = if (old != null && was != null && v.hpHz == was.hpHz && v.hpQ == was.hpQ) {
                old.highPass
            } else if (v.hpHz > HP_BYPASS_HZ) {
                highPass(min(v.hpHz, sampleRate * LP_BYPASS_SHARE), max(0.1, v.hpQ), sampleRate)
            } else {
                null
            },
            lowPass = if (old != null && was != null && v.lpHz == was.lpHz) {
                old.lowPass
            } else if (v.lpHz < sampleRate * LP_BYPASS_SHARE) {
                lowPass(max(20.0, v.lpHz), BlendMix.qRest, sampleRate)
            } else {
                null
            },
        )
    }

    /** Совпадают ли ручки, от которых зависят фильтры (громкость и эхо в них не входят). */
    private fun same(a: DeckValues, b: DeckValues): Boolean =
        a.low == b.low && a.mid == b.mid && a.high == b.high && a.hpHz == b.hpHz && a.hpQ == b.hpQ && a.lpHz == b.lpHz
}

/**
 * Сдвиг тона без смены темпа: две головки чтения со сдвигом в пол-периода окна и весом sin² (порт `PitchShifter`
 * из `ios/Sonar/Playback/SoundFX.swift`). `ratio` — множитель частоты (2 — октава вверх, 1 — без сдвига).
 */
internal class PitchShifter {
    private val buffer = FloatArray(SIZE)
    private var write = 0
    private var phase = 0.0

    fun reset() {
        buffer.fill(0f)
        write = 0
        phase = 0.0
    }

    fun process(x: Float, ratio: Double): Float {
        buffer[write] = x
        phase += (1 - ratio) / WINDOW
        phase -= floor(phase)
        val p1 = phase
        val p2 = if (p1 + 0.5 >= 1) p1 - 0.5 else p1 + 0.5
        val s = sin(PI * p1)
        val g1 = (s * s).toFloat()
        val y = read(write + SIZE - p1 * WINDOW) * g1 + read(write + SIZE - p2 * WINDOW) * (1 - g1)
        write = (write + 1) and MASK
        return y
    }

    private fun read(position: Double): Float {
        val i = position.toInt()
        val f = (position - i).toFloat()
        return buffer[i and MASK] * (1 - f) + buffer[(i + 1) and MASK] * f
    }

    companion object {
        const val WINDOW = 2048.0
        private const val SIZE = 4096
        private const val MASK = SIZE - 1
    }
}

/**
 * Ядро цепочки без Android: блок отсчётов (чередование каналов, Float) обрабатывается на месте. Один блок —
 * [beginBlock] (забрать команды, решить, нужна ли обработка) и, если нужна, [processBlock].
 */
internal class BlendDspCore {
    private class Inbox {
        var program: BlendDeckProgram? = null
        var echoDelaySec = 0.0
        var restart = false
        var ramps = ArrayList<BlendRamp>()
        var shift = 1.0
        var anchorMs: Double? = null
        var version = 0
    }

    private val lock = ReentrantLock()
    private val inbox = Inbox()

    // звуковой поток
    private var seen = 0
    private var ready = false
    private var fresh = false
    private var sampleRate = 44_100.0
    private var channels = 0
    private val automation = BlendDeckAutomation()
    private var shift = 1.0
    private var pitchMix = 0f
    private var lastValues = BlendDeckAutomation.REST
    private var lastFilters = DeckFilters(null, null, null, null, null)
    private var echoHp = Biquad.IDENTITY
    private var echoSeconds = 0.0
    private var delaySamples = 0
    private var delayLength = 1
    private var delayWrite = 0
    private var tailFrames = 0
    private var delay = FloatArray(0)
    private var states = DoubleArray(0)
    private var shifters: List<PitchShifter> = emptyList()

    // время файла: точка отсчёта и сколько кадров прошло после неё
    private var baseMs = 0.0
    private var sinceFrames = 0L
    private var positionKnown = false

    @Volatile
    private var publishedMs = Double.NaN

    /** Время файла на первом кадре текущего блока (null — не знаем: кривые стоят). */
    private var blockStartMs: Double? = null

    // MARK: главный поток

    /** Новый переход (null — дек снова обычный). Рампы и сдвиг тона сбрасываются. */
    fun start(program: BlendDeckProgram?, echoDelaySec: Double) = locked {
        inbox.program = program
        inbox.echoDelaySec = echoDelaySec
        inbox.restart = true
        inbox.ramps = ArrayList()
        inbox.shift = 1.0
        inbox.version += 1
    }

    fun ramp(ramp: BlendRamp) = locked {
        inbox.ramps.add(ramp)
        inbox.version += 1
    }

    /** Сдвиг тона, множитель частоты (1 — без сдвига). */
    fun setShift(ratio: Double) = locked {
        inbox.shift = ratio
        inbox.version += 1
    }

    /** С этого момента кадр процессора — это [ms] времени файла (после загрузки с позиции или перемотки). */
    fun anchor(ms: Double) = locked {
        inbox.anchorMs = ms
        inbox.version += 1
    }

    /** Где сейчас процессор в файле, мс; NaN — не знаем (ещё ничего не обработано). */
    val positionMs: Double get() = publishedMs

    private inline fun locked(block: () -> Unit) {
        lock.lock()
        try {
            block()
        } finally {
            lock.unlock()
        }
    }

    // MARK: звуковой поток

    fun prepare(rate: Double, channelCount: Int) {
        resetCount.incrementAndGet()
        sampleRate = if (rate > 0) rate else 44_100.0
        channels = min(max(0, channelCount), MAX_CHANNELS)
        delayLength = (BlendChain.ECHO_MAX_SEC * sampleRate).toInt() + 1
        delay = FloatArray(delayLength * max(1, channels))
        states = DoubleArray(FILTER_SLOTS * MAX_CHANNELS * STATE_SIZE)
        shifters = List(channels) { PitchShifter() }
        echoHp = BlendDspMath.highPass(BlendChain.ECHO_HP_HZ, BlendMix.qRest, sampleRate)
        updateDelay()
        clear()
        lastFilters = BlendDspMath.filters(lastValues, sampleRate)
        ready = channels > 0
        // новый поток: позицию назвал дек (`anchor`) — берём её, иначе считаем с начала файла
        positionKnown = false
        pullAnchorOnly()
        if (!positionKnown) setBase(0.0)
    }

    fun unprepare() {
        ready = false
    }

    /**
     * Сколько раз цепочку сбрасывали с запуска (`flush` — слив потока при перемотке или записи `PlaybackParameters`,
     * `prepare` — новая настройка). Считает звуковой поток, читает главный: журнал перехода `AUDIO_GRAPH_RESET`.
     */
    val resets: Int get() = resetCount.get()

    private val resetCount = AtomicInteger()

    /** Перемотка или сбой потока: память фильтров и эха — в ноль; время файла продолжается от последнего известного. */
    fun flush() {
        resetCount.incrementAndGet()
        baseMs = currentMs() ?: baseMs
        sinceFrames = 0
        clear()
        pullAnchorOnly()
    }

    /**
     * Начало блока в [frames] кадров: забрать команды и решить, нужна ли обработка. false — переход не идёт,
     * блок идёт насквозь ([processBlock] звать не надо).
     */
    fun beginBlock(frames: Int): Boolean {
        if (!ready || frames <= 0) return false
        pullInbox()
        val busy = !automation.isIdle || shift != 1.0 || pitchMix > 0f || tailFrames > 0
        blockStartMs = currentMs()
        sinceFrames += frames
        publishedMs = currentMs() ?: Double.NaN
        return busy
    }

    /** Обработать блок на месте; звать только после [beginBlock] == true с тем же [frames]. */
    fun processBlock(buf: FloatArray, frames: Int) {
        val msPerFrame = 1000.0 / sampleRate
        val startMs = blockStartMs
        // сразу после новой программы ход громкости — не от покоя (1), а от первого значения: иначе B хлопнет
        var gain: Float? = if (fresh) null else automation.current.gain.toFloat()
        fresh = false
        var first = 0
        while (first < frames) {
            val count = min(SUB_FRAMES, frames - first)
            val dt = count / sampleRate
            val wet0 = automation.echoReturn.toFloat()
            val values = automation.step(startMs?.plus((first + count) * msPerFrame), dt)
            if (values != lastValues) {
                lastFilters = BlendDspMath.filters(values, sampleRate, lastFilters, lastValues)
                lastValues = values
            }
            val mix0 = pitchMix
            val target = if (abs(shift - 1) > PITCH_EPSILON) 1f else 0f
            val stepMix = (dt / BlendChain.PITCH_XFADE_SEC).toFloat()
            pitchMix = if (target > pitchMix) min(target, pitchMix + stepMix) else max(target, pitchMix - stepMix)
            val echoOn = values.echoSend > 0 || values.feedback > 0
            tailFrames = if (echoOn) delaySamples * ECHO_TAIL_REPEATS else max(0, tailFrames - count)
            val g1 = values.gain.toFloat()
            runSub(buf, first, count, gain ?: g1, g1, lastFilters, values, delaySamples > 0 && (echoOn || tailFrames > 0),
                wet0, automation.echoReturn.toFloat(), mix0, pitchMix)
            gain = g1
            first += count
        }
    }

    private fun runSub(
        buf: FloatArray,
        first: Int,
        count: Int,
        gain0: Float,
        gain1: Float,
        f: DeckFilters,
        v: DeckValues,
        echo: Boolean,
        wet0: Float,
        wet1: Float,
        mix0: Float,
        mix1: Float,
    ) {
        val send = v.echoSend.toFloat()
        val feedback = v.feedback.coerceIn(0.0, BlendMix.ECHO_FEEDBACK).toFloat()
        for (i in 0 until count) {
            val frame = first + i
            // Последний участок может быть короче 64 кадров.
            val t = i.toFloat() / count
            val gain = gain0 + (gain1 - gain0) * t
            val mix = mix0 + (mix1 - mix0) * t
            val w = delayWrite
            for (ch in 0 until channels) {
                val index = frame * channels + ch
                val st = ch * FILTER_SLOTS
                var y = buf[index] * gain
                f.low?.let { y = filter(y, st, it) }
                f.mid?.let { y = filter(y, st + 1, it) }
                f.high?.let { y = filter(y, st + 2, it) }
                f.highPass?.let { y = filter(y, st + 3, it) }
                f.lowPass?.let { y = filter(y, st + 4, it) }
                if (echo) {
                    val line = ch * delayLength
                    val d = delay[line + (w - delaySamples + delayLength) % delayLength]
                    delay[line + w] = y * send + feedback * filter(d, st + 5, echoHp)
                    y += d * (wet0 + (wet1 - wet0) * t)
                }
                if (mix > 0f) {
                    val wet = shifters[ch].process(y, shift)
                    y += (wet - y) * mix
                }
                buf[index] = y
            }
            delayWrite = (w + 1) % delayLength
        }
    }

    /** Один отсчёт через biquad в слоте [slot] (Direct Form I, память — Double). */
    private fun filter(x: Float, slot: Int, c: Biquad): Float {
        val m = slot * STATE_SIZE
        val s = states
        val y = c.b0 * x + c.b1 * s[m] + c.b2 * s[m + 1] - c.a1 * s[m + 2] - c.a2 * s[m + 3]
        s[m + 1] = s[m]
        s[m] = x.toDouble()
        s[m + 3] = s[m + 2]
        // денормалы на тихих хвостах тормозят процессор — гасим их
        s[m + 2] = if (abs(y) < DENORMAL) 0.0 else y
        return y.toFloat()
    }

    private fun pullInbox() {
        if (!lock.tryLock()) return
        val box: Inbox
        try {
            if (inbox.version == seen) return
            seen = inbox.version
            box = Inbox().also {
                it.program = inbox.program
                it.echoDelaySec = inbox.echoDelaySec
                it.restart = inbox.restart
                it.ramps = inbox.ramps
                it.shift = inbox.shift
                it.anchorMs = inbox.anchorMs
            }
            inbox.ramps = ArrayList()
            inbox.restart = false
            inbox.anchorMs = null
        } finally {
            lock.unlock()
        }
        box.anchorMs?.let { setBase(it) }
        if (box.restart) {
            automation.start(box.program)
            fresh = true
            echoSeconds = if (box.echoDelaySec.isFinite()) box.echoDelaySec.coerceIn(0.0, BlendChain.ECHO_MAX_SEC) else 0.0
            updateDelay()
            clear()
        }
        for (ramp in box.ramps) automation.enqueue(ramp)
        shift = box.shift
    }

    /** При сбросе потока забрать только точку отсчёта: остальные команды ждут блока. */
    private fun pullAnchorOnly() {
        if (!lock.tryLock()) return
        val anchor: Double?
        try {
            anchor = inbox.anchorMs
            inbox.anchorMs = null
        } finally {
            lock.unlock()
        }
        anchor?.let { setBase(it) }
    }

    private fun setBase(ms: Double) {
        baseMs = ms
        sinceFrames = 0
        positionKnown = true
    }

    private fun currentMs(): Double? = if (positionKnown) baseMs + sinceFrames * 1000.0 / sampleRate else null

    private fun updateDelay() {
        delaySamples = min(delayLength - 1, Math.round(echoSeconds * sampleRate).toInt())
    }

    private fun clear() {
        states.fill(0.0)
        delay.fill(0f)
        tailFrames = 0
        pitchMix = 0f
        delayWrite = 0
        shifters.forEach { it.reset() }
    }

    companion object {
        const val SUB_FRAMES = 64
        const val MAX_CHANNELS = 8
        private const val FILTER_SLOTS = 6
        private const val STATE_SIZE = 4

        /** Хвост эха после выключения посыла — столько задержек (обратная связь ≤ 0,5 — за 8 повторов затихает). */
        const val ECHO_TAIL_REPEATS = 8
        private const val PITCH_EPSILON = 0.0005
        private const val DENORMAL = 1e-20
    }
}

/** `AudioProcessor` Media3 вокруг [BlendDspCore]: PCM 16 бит и Float; другие форматы — мимо. */
@UnstableApi
class BlendDeckDsp : BaseAudioProcessor() {
    internal val core = BlendDspCore()
    private var isFloat = false
    private var channels = 0
    private var scratch = FloatArray(0)

    // Single audio-thread writer; publish frames after copying/processing, including valid silent PCM.
    // Order matters: a reader seeing a new serial also sees the epoch of that block.
    @Volatile var renderedBlocks = 0L
        private set
    @Volatile var renderedEpoch = -1
        private set
    @Volatile var renderedAtNanos = Long.MIN_VALUE
        private set

    private fun noteOutput(frames: Int) {
        if (frames <= 0) return
        renderedEpoch = resets
        renderedAtNanos = System.nanoTime()
        renderedBlocks += 1
    }

    /** Новый переход; null — дек снова обычный. */
    fun start(program: BlendDeckProgram?, echoDelaySec: Double) = core.start(program, echoDelaySec)

    fun ramp(ramp: BlendRamp) = core.ramp(ramp)

    fun setShift(ratio: Double) = core.setShift(ratio)

    /** Следующий кадр процессора — это [ms] времени файла. */
    fun anchor(ms: Double) = core.anchor(ms)

    /** Где процессор в файле, мс; NaN — неизвестно. */
    val positionMs: Double get() = core.positionMs

    /** Сколько раз цепочку сбрасывали с запуска (`AUDIO_GRAPH_RESET` в журнале перехода). */
    val resets: Int get() = core.resets

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) return AudioFormat.NOT_SET
        isFloat = encoding == C.ENCODING_PCM_FLOAT
        channels = inputAudioFormat.channelCount
        core.prepare(inputAudioFormat.sampleRate.toDouble(), channels)
        return inputAudioFormat
    }

    override fun onFlush() = core.flush()

    override fun onReset() {
        core.unprepare()
        scratch = FloatArray(0)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val output = replaceOutputBuffer(size)
        val bytesPerSample = if (isFloat) BYTES_FLOAT else BYTES_PCM16
        val frames = size / (bytesPerSample * max(1, channels))
        if (frames == 0 || channels > BlendDspCore.MAX_CHANNELS || !core.beginBlock(frames)) {
            output.put(inputBuffer)
            output.flip()
            noteOutput(frames)
            return
        }
        val samples = frames * channels
        if (scratch.size < samples) scratch = FloatArray(samples)
        for (i in 0 until samples) {
            scratch[i] = if (isFloat) inputBuffer.getFloat() else inputBuffer.getShort() * PCM16_SCALE
        }
        core.processBlock(scratch, frames)
        for (i in 0 until samples) {
            if (isFloat) {
                output.putFloat(scratch[i])
            } else {
                output.putShort((scratch[i] * PCM16_FULL).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        }
        // хвост блока, не кратный кадру, проходит как есть
        output.put(inputBuffer)
        output.flip()
        noteOutput(frames)
    }

    private companion object {
        const val BYTES_PCM16 = 2
        const val BYTES_FLOAT = 4
        const val PCM16_FULL = 32768f
        const val PCM16_SCALE = 1f / PCM16_FULL
    }
}
