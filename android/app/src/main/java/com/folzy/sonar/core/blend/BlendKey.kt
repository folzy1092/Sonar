package com.folzy.sonar.core.blend

import kotlin.math.pow
import kotlin.math.sqrt

// Тональность трека для сведения (docs/BLEND.md §4.3, п. 8) — порт `ios/Sonar/Core/Blend/BlendKey.swift`
// ↔ `windows/src/player/blend/key.ts`; менять во всех местах.
//
// Хрома за трек (энергия уже взвешивает кадры) и корреляция с профилями Темперли, 24 тональности.
// `key` 0…11 — мажор (до = 0), 12…23 — минор (ля минор = 21). Уверенность — разница лучшей и второй
// корреляции, умноженная на «чёткость» хромы: у шума все классы почти равны, и любая корреляция там случайна.

/** Тональность (`key` — null, если не знаем) и её уверенность 0…1. */
data class BlendKeyResult(val key: Int?, val keyConf: Double)

object BlendKey {
    val major = doubleArrayOf(5.0, 2.0, 3.5, 2.0, 4.5, 4.0, 2.0, 4.5, 2.0, 3.5, 1.5, 4.0)
    val minor = doubleArrayOf(5.0, 2.0, 3.5, 4.5, 2.0, 4.0, 2.0, 4.5, 3.5, 2.0, 1.5, 4.0)

    /** Ниже — «не знаем». */
    const val KEY_CONF_MIN = 0.15

    /** Коэффициент вариации хромы, начиная с которого она считается чёткой. */
    const val CLEAR_CV = 0.5

    private fun pearson(a: DoubleArray, b: DoubleArray): Double {
        val n = a.size.toDouble()
        val ma = a.sum() / n
        val mb = b.sum() / n
        var ab = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in a.indices) {
            ab += (a[i] - ma) * (b[i] - mb)
            aa += (a[i] - ma).pow(2)
            bb += (b[i] - mb).pow(2)
        }
        return if (aa > 0 && bb > 0) ab / sqrt(aa * bb) else 0.0
    }

    /** Профиль, повёрнутый к тонике `tonic`. */
    private fun rotated(profile: DoubleArray, tonic: Int): DoubleArray =
        DoubleArray(profile.size) { profile[(it - tonic + 12) % 12] }

    private class Score(val key: Int, val r: Double)

    /** Тональность по хроме из 12 чисел. */
    fun keyOfChroma(chroma: DoubleArray): BlendKeyResult {
        val total = chroma.sum()
        if (total <= 0) return BlendKeyResult(null, 0.0)
        val scores = ArrayList<Score>(24)
        for (t in 0 until 12) {
            scores.add(Score(t, pearson(chroma, rotated(major, t))))
            scores.add(Score(12 + t, pearson(chroma, rotated(minor, t))))
        }
        // Устойчивая сортировка по убыванию, как `Array.prototype.sort` в JS: при равенстве — порядок вставки.
        val ranked = scores.sortedByDescending { it.r }
        val mean = total / 12
        val cv = sqrt(chroma.sumOf { (it - mean).pow(2) } / 12) / mean
        val keyConf = maxOf(0.0, minOf(1.0, (ranked[0].r - ranked[1].r) * minOf(1.0, cv / CLEAR_CV)))
        return BlendKeyResult(
            if (keyConf < KEY_CONF_MIN) null else ranked[0].key,
            BlendMath.jsRound(keyConf * 1000) / 1000,
        )
    }

    /** Тональность отрезка [startMs, endMs) трека. */
    fun key(f: BlendFrames, startMs: Double, endMs: Double): BlendKeyResult {
        val chroma = DoubleArray(12)
        val a = maxOf(0, BlendMath.jsRoundInt(BlendFeatures.frameAt(startMs)))
        val b = minOf(f.count, BlendMath.jsRoundInt(BlendFeatures.frameAt(endMs)))
        for (i in a until b) {
            for (c in 0 until 12) chroma[c] += f.chroma[i * 12 + c].toDouble()
        }
        return keyOfChroma(chroma)
    }
}
