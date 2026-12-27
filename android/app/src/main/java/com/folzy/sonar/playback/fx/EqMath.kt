package com.folzy.sonar.playback.fx

import com.folzy.sonar.playback.SoundMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// Эквалайзер без Android: полосы, пресеты, разбор и запись кривой, коэффициенты фильтров. Порт `Equalizer` и `Biquad`
// из `ios/Sonar/Playback/PlayerDSP.swift` (ПК — `windows/src/player/eq.svelte.ts`). К звуку это применяет `Equalizer`
// (`AudioProcessor` Media3). **Менять во всех местах: ПК, iOS, Android — частоты, `maxDb`, `q`, пресеты, формулы.**

object EqMath {
    val frequencies: List<Double> = listOf(32.0, 64.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 12000.0, 16000.0, 20000.0)
    const val BANDS = 12
    const val MAX_DB = 12.0
    const val Q = 1.1

    /** Ключи настроек (как на iOS и ПК): кривая — 12 чисел через запятую, переключатель — bool. */
    const val GAINS_KEY = "audio.eq"
    const val ENABLED_KEY = "audio.eq_enabled"

    /** Ниже этого усиление не считается: полоса без фильтра. */
    private const val FLAT_EPSILON_DB = 0.05

    /** Полоса выше этой доли частоты Найквиста — без фильтра. */
    private const val NYQUIST_MARGIN = 0.5 * 0.98

    val flat: List<Double> = List(BANDS) { 0.0 }

    class Preset(val name: String, val gains: List<Double>)

    // те же кривые, что у ПК, — по одной-две из каждой вкладки; имена — ключи `t(...)` для экрана
    //                                          32   64  125  250  500   1k   2k   4k   8k  12k  16k  20k
    val presets: List<Preset> = listOf(
        Preset("Нейтральный", listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)),
        Preset("Hi-Fi", listOf(2.0, 1.5, 0.5, 0.0, -0.5, 0.0, 0.5, 1.5, 2.0, 2.5, 2.5, 2.0)),
        Preset("Чёткость", listOf(0.0, 0.0, -0.5, -1.0, 0.0, 1.0, 2.5, 3.0, 2.5, 2.0, 1.5, 1.0)),
        Preset("Тепло", listOf(2.5, 3.0, 2.5, 1.5, 0.5, 0.0, -0.5, -1.0, -1.5, -2.0, -2.0, -2.5)),
        Preset("Наушники", listOf(3.0, 2.5, 1.0, 0.0, -0.5, -0.5, 0.5, 1.0, 0.5, 1.0, 1.5, 1.0)),
        Preset("Ночь", listOf(-1.5, -1.0, -0.5, 0.0, 0.5, 1.0, 1.0, 0.0, -1.0, -2.0, -2.5, -3.0)),
        Preset("Басы", listOf(7.0, 6.0, 5.0, 3.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)),
        Preset("Вокал", listOf(-2.0, -2.0, -1.0, 0.0, 2.0, 4.0, 4.0, 3.0, 1.0, 0.0, -1.0, -1.0)),
        Preset("Высокие", listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 2.0, 4.0, 5.0, 6.0, 6.0)),
        Preset("Громче", listOf(4.0, 3.0, 1.0, 0.0, -1.0, -1.0, 0.0, 1.0, 2.0, 3.0, 4.0, 4.0)),
        Preset("Рок", listOf(4.0, 3.0, 2.0, 0.5, -1.0, -0.5, 1.0, 2.5, 3.5, 3.5, 3.0, 2.5)),
        Preset("Хип-хоп", listOf(5.0, 4.5, 3.0, 1.0, -0.5, -1.0, 0.5, 1.0, 1.5, 1.5, 1.0, 0.5)),
        Preset("Электроника", listOf(4.5, 4.0, 1.5, 0.0, -1.0, 0.0, -0.5, 1.0, 3.0, 4.0, 4.0, 3.5)),
        Preset("Фонк", listOf(6.0, 5.0, 3.0, -0.5, -1.5, -1.0, 0.5, 2.0, 3.0, 2.5, 2.0, 1.5)),
        Preset("Лоу-фай", listOf(2.0, 2.5, 2.0, 1.0, 0.5, 0.0, -1.0, -2.0, -3.0, -3.5, -4.0, -4.0)),
    )

    /** 32 → «32», 1000 → «1k», 12000 → «12k». */
    fun label(frequency: Double): String =
        if (frequency >= 1000) "${formatted(frequency / 1000)}k" else formatted(frequency)

    /** ±12 дБ, шаг 0.1. */
    fun clamp(db: Double): Double {
        if (!db.isFinite()) return 0.0
        return SoundMath.roundHalfAway(max(-MAX_DB, min(MAX_DB, db)) * 10) / 10
    }

    /** «0,1.5,-2,…» → 12 чисел; пусто или не 12 чисел — ровная кривая. */
    fun parse(raw: String): List<Double> {
        val parts = raw.split(',').map { it.trim().toDoubleOrNull() }
        if (parts.size != BANDS || parts.any { it == null || !it.isFinite() }) return flat
        return parts.map { clamp(it!!) }
    }

    fun encode(gains: List<Double>): String = gains.joinToString(",") { formatted(clamp(it)) }

    fun isFlat(gains: List<Double>): Boolean = gains.all { abs(it) < FLAT_EPSILON_DB }

    /** Кривая приведена к 12 числам в ±12 дБ: лишнее отброшено, недостающее — 0. */
    fun normalize(gains: List<Double>): List<Double> = List(BANDS) { clamp(gains.getOrElse(it) { 0.0 }) }

    /** Какой пресет сейчас (кривая совпадает до 0.05 дБ), иначе null — «Свой». */
    fun presetMatching(gains: List<Double>): Preset? = presets.firstOrNull { preset ->
        preset.gains.size == gains.size && preset.gains.indices.all { abs(preset.gains[it] - gains[it]) < FLAT_EPSILON_DB }
    }

    fun available(frequency: Double, sampleRate: Double) = frequency < sampleRate * NYQUIST_MARGIN

    /** Фильтры кривой для частоты дискретизации. Полоса выше половины частоты — без фильтра. */
    fun filters(gains: List<Double>, sampleRate: Double): List<Biquad> = frequencies.indices.map { i ->
        val gain = gains.getOrElse(i) { 0.0 }
        val f = frequencies[i]
        when {
            abs(gain) < FLAT_EPSILON_DB || !available(f, sampleRate) -> Biquad.IDENTITY
            i == 0 -> Biquad.lowShelf(f, gain, sampleRate)
            i == BANDS - 1 -> Biquad.highShelf(f, gain, sampleRate)
            else -> Biquad.peaking(f, gain, Q, sampleRate)
        }
    }

    private fun formatted(value: Double): String =
        if (value == kotlin.math.round(value)) value.toInt().toString() else String.format(java.util.Locale.ROOT, "%.1f", value)
}

/**
 * Биквадратный фильтр (RBJ Audio EQ Cookbook, те же формулы, что у `BiquadFilterNode` Web Audio). Коэффициенты уже
 * поделены на a0.
 */
data class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
    val isIdentity: Boolean get() = this == IDENTITY

    /** Усиление фильтра на частоте, дБ — для тестов и кривой на экране. */
    fun responseDb(frequency: Double, sampleRate: Double): Double {
        val w = 2 * PI * frequency / sampleRate
        // H(e^jw) = (b0 + b1 e^-jw + b2 e^-2jw) / (1 + a1 e^-jw + a2 e^-2jw)
        val nr = b0 + b1 * cos(w) + b2 * cos(2 * w)
        val ni = -(b1 * sin(w) + b2 * sin(2 * w))
        val dr = 1 + a1 * cos(w) + a2 * cos(2 * w)
        val di = -(a1 * sin(w) + a2 * sin(2 * w))
        return 20 * log10(sqrt((nr * nr + ni * ni) / (dr * dr + di * di)))
    }

    companion object {
        val IDENTITY = Biquad(1.0, 0.0, 0.0, 0.0, 0.0)

        fun peaking(frequency: Double, gainDb: Double, q: Double, sampleRate: Double): Biquad {
            val a = 10.0.pow(gainDb / 40)
            val w0 = 2 * PI * frequency / sampleRate
            val alpha = sin(w0) / (2 * q)
            val cosw = cos(w0)
            return normalized(1 + alpha * a, -2 * cosw, 1 - alpha * a, 1 + alpha / a, -2 * cosw, 1 - alpha / a)
        }

        /** Полка с наклоном S = 1, как `lowshelf` Web Audio. */
        fun lowShelf(frequency: Double, gainDb: Double, sampleRate: Double): Biquad {
            val a = 10.0.pow(gainDb / 40)
            val w0 = 2 * PI * frequency / sampleRate
            val cosw = cos(w0)
            val alpha = sin(w0) / 2 * sqrt(2.0)
            val k = 2 * sqrt(a) * alpha
            return normalized(
                a * ((a + 1) - (a - 1) * cosw + k),
                2 * a * ((a - 1) - (a + 1) * cosw),
                a * ((a + 1) - (a - 1) * cosw - k),
                (a + 1) + (a - 1) * cosw + k,
                -2 * ((a - 1) + (a + 1) * cosw),
                (a + 1) + (a - 1) * cosw - k,
            )
        }

        fun highShelf(frequency: Double, gainDb: Double, sampleRate: Double): Biquad {
            val a = 10.0.pow(gainDb / 40)
            val w0 = 2 * PI * frequency / sampleRate
            val cosw = cos(w0)
            val alpha = sin(w0) / 2 * sqrt(2.0)
            val k = 2 * sqrt(a) * alpha
            return normalized(
                a * ((a + 1) + (a - 1) * cosw + k),
                -2 * a * ((a - 1) + (a + 1) * cosw),
                a * ((a + 1) + (a - 1) * cosw - k),
                (a + 1) - (a - 1) * cosw + k,
                2 * ((a - 1) - (a + 1) * cosw),
                (a + 1) - (a - 1) * cosw - k,
            )
        }

        private fun normalized(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) =
            Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }
}
