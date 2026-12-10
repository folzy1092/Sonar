package com.folzy.sonar.core.blend

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin

// Быстрое преобразование Фурье для анализа сведения (docs/BLEND.md §4.3) — порт `ios/Sonar/Core/Blend/BlendFFT.swift`
// ↔ `windows/src/player/blend/fft.ts`; менять во всех местах. Радикс-2, на месте, таблицы поворотов и перестановки
// считаются один раз на размер.
//
// Хранение — `Float` (как `Float32Array` на ПК), арифметика — `Double` (как `number` в JS): так тот же трек даёт
// тот же результат на ПК, iPhone и Android. Здесь же — `BlendMath`: арифметика «как в JS» (в Swift она лежит
// в BlendFFT.swift и BlendCamelot.swift).

class BlendFFT(val size: Int) {
    private val rev: IntArray
    private val cosTable: FloatArray
    private val sinTable: FloatArray

    init {
        require(size >= 2 && size and (size - 1) == 0) { "FFT: размер $size — не степень двойки" }
        val bits = Integer.numberOfTrailingZeros(size)
        rev = IntArray(size) { i ->
            var r = 0
            for (b in 0 until bits) r = r or (((i shr b) and 1) shl (bits - 1 - b))
            r
        }
        cosTable = FloatArray(size / 2) { cos((-2 * PI * it.toDouble()) / size.toDouble()).toFloat() }
        sinTable = FloatArray(size / 2) { sin((-2 * PI * it.toDouble()) / size.toDouble()).toFloat() }
    }

    /** Прямое преобразование на месте: `re`, `im` длиной `size`. */
    fun transform(re: FloatArray, im: FloatArray) {
        require(re.size == size && im.size == size) { "FFT: длина не $size" }
        val n = size
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val step = n / len
            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val wr = cosTable[k * step].toDouble()
                    val wi = sinTable[k * step].toDouble()
                    val a = start + k
                    val b = a + half
                    val rb = re[b].toDouble()
                    val ib = im[b].toDouble()
                    val xr = rb * wr - ib * wi
                    val xi = rb * wi + ib * wr
                    val ra = re[a].toDouble()
                    val ia = im[a].toDouble()
                    re[b] = (ra - xr).toFloat()
                    im[b] = (ia - xi).toFloat()
                    re[a] = (ra + xr).toFloat()
                    im[a] = (ia + xi).toFloat()
                }
                start += len
            }
            len = len shl 1
        }
    }

    companion object {
        /** Окно Ханна длиной `n`. */
        fun hann(n: Int): FloatArray =
            FloatArray(n) { (0.5 - 0.5 * cos((2 * PI * it.toDouble()) / (n - 1).toDouble())).toFloat() }
    }
}

/** Округления и остатки как в JS: на ПК и iPhone те же числа должны получаться бит в бит. */
object BlendMath {
    /** `Math.round`: ближайшее целое, половина — вверх (к +∞). */
    fun jsRound(x: Double): Double {
        val down = floor(x)
        return if (x - down >= 0.5) down + 1 else down
    }

    /** `Math.round` в целое. */
    fun jsRoundInt(x: Double): Int = jsRound(x).toInt()

    /** Остаток со знаком делителя. */
    fun mod(x: Int, m: Int): Int = ((x % m) + m) % m

    fun mod(x: Double, m: Double): Double = ((x % m) + m) % m

    /** `Math.round(x · 10^digits) / 10^digits`. */
    fun round(x: Double, digits: Int): Double {
        val p = 10.0.pow(digits.toDouble())
        return jsRound(x * p) / p
    }

    fun clamp(x: Double, lo: Double, hi: Double): Double = minOf(hi, maxOf(lo, x))
}
