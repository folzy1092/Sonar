package com.folzy.sonar.core.stats

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// Цвета итогов — порт `RecapColors` из `ios/Sonar/Core/Stats/Recap.swift` и нужных ему кусков `Palette.swift`
// (OKLCH, k-means по обложке, `pickAccent`). **Менять в обоих местах: iOS и Android (и ПК `recapColors`).**
// Полной темы под обложку на Android ещё нет (`ui/theme/Theme.kt`), поэтому формулы лежат здесь, а не в `Palette`.

/** sRGB, каналы 0…255. */
data class Rgb(val r: Double, val g: Double, val b: Double) {
    constructor(r: Int, g: Int, b: Int) : this(r.toDouble(), g.toDouble(), b.toDouble())

    internal val valid: Boolean get() = r in 0.0..255.0 && g in 0.0..255.0 && b in 0.0..255.0

    /** ARGB для `Color(...)`: непрозрачный. */
    val argb: Int get() = (0xFF shl 24) or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)

    companion object {
        private const val CHANNEL_MAX = 255
        private const val HEX_LENGTH = 6
        private const val BYTE = 0xFF

        private fun channel(v: Double): Int = v.roundToInt().coerceIn(0, CHANNEL_MAX)

        /** `#RRGGBB` из реестра сервисов; не разобрали — null. */
        fun fromHex(hex: String): Rgb? {
            val s = hex.removePrefix("#")
            if (s.length != HEX_LENGTH) return null
            val v = s.toLongOrNull(16) ?: return null
            return Rgb(((v shr 16) and BYTE.toLong()).toDouble(), ((v shr 8) and BYTE.toLong()).toDouble(), (v and BYTE.toLong()).toDouble())
        }

        /** ARGB-пиксель Android (`Bitmap.getPixels`) → канал без прозрачности. */
        fun ofPixel(pixel: Int) = Rgb((pixel shr 16) and BYTE, (pixel shr 8) and BYTE, pixel and BYTE)
    }
}

data class Lch(val l: Double, val c: Double, val h: Double)

/** OKLCH ↔ sRGB — `Palette.oklch` / `Palette.rgb` / `fitGamut` iPhone. */
object Oklch {
    private const val BYTE_MAX = 255.0
    private const val GAMMA_BREAK = 0.04045
    private const val LINEAR_BREAK = 0.0031308
    private const val GAMUT_EPS = 1e-4
    private const val GAMUT_STEPS = 18
    private const val DEGREES = 360.0

    private fun toLin(v: Double): Double {
        val x = v / BYTE_MAX
        return if (x <= GAMMA_BREAK) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)
    }

    private fun fromLin(v: Double): Double =
        (if (v <= LINEAR_BREAK) 12.92 * v else 1.055 * v.pow(1 / 2.4) - 0.055) * BYTE_MAX

    fun of(c: Rgb): Lch {
        val r = toLin(c.r)
        val g = toLin(c.g)
        val b = toLin(c.b)
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        val bigL = 0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s
        val a = 1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s
        val bb = 0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s
        var h = Math.toDegrees(atan2(bb, a))
        if (h < 0) h += DEGREES
        return Lch(bigL, sqrt(a * a + bb * bb), h)
    }

    private fun linear(x: Lch): Triple<Double, Double, Double> {
        val rad = Math.toRadians(x.h)
        val a = x.c * cos(rad)
        val b = x.c * sin(rad)
        val l = (x.l + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val m = (x.l - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val s = (x.l - 0.0894841775 * a - 1.291485548 * b).pow(3)
        return Triple(
            4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
            -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
            -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s,
        )
    }

    private fun inGamut(x: Lch): Boolean {
        val (r, g, b) = linear(x)
        return listOf(r, g, b).all { it >= -GAMUT_EPS && it <= 1 + GAMUT_EPS }
    }

    /** Вписать в sRGB: та же светлота и оттенок, насыщенность меньше. */
    fun fitGamut(x: Lch): Lch {
        if (inGamut(x)) return x
        var lo = 0.0
        var hi = x.c
        repeat(GAMUT_STEPS) {
            val mid = (lo + hi) / 2
            if (inGamut(x.copy(c = mid))) lo = mid else hi = mid
        }
        return x.copy(c = lo)
    }

    fun rgb(x: Lch): Rgb {
        val (r, g, b) = linear(fitGamut(x))
        val ch = { v: Double -> fromLin(v.coerceIn(0.0, 1.0)).coerceIn(0.0, BYTE_MAX).roundToInt().toDouble() }
        return Rgb(ch(r), ch(g), ch(b))
    }
}

/** Акцент обложки — `Palette.kmeans` / `pickAccent` iPhone (k = 5, 8 проходов, стартовые центры по равным шагам). */
object CoverAccent {
    private const val K = 5
    private const val ITERATIONS = 8
    private const val ALPHA_MIN = 128
    private const val L_MIN = 0.1
    private const val L_MAX = 0.92
    private const val S_MIN = 0.15
    private const val BYTE_MAX = 255.0

    /** Сторона уменьшенной обложки, с которой берутся пиксели (как на iPhone). */
    const val SIDE = 48

    private class Cluster(val color: Rgb, val share: Double)

    /** Насыщенность и светлота HSL. */
    private fun sl(c: Rgb): Pair<Double, Double> {
        val r = c.r / BYTE_MAX
        val g = c.g / BYTE_MAX
        val b = c.b / BYTE_MAX
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val l = (mx + mn) / 2
        if (mx == mn) return 0.0 to l
        val d = mx - mn
        return (if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)) to l
    }

    private fun dist(p: Rgb, c: Rgb): Double = (p.r - c.r).pow(2) + (p.g - c.g).pow(2) + (p.b - c.b).pow(2)

    internal fun darkField(x: Lch): Boolean =
        x.l >= 0.15 && x.l < 0.45 && x.c > (x.l * 0.08).coerceIn(0.015, 0.03)

    // Как в palette.ts, считаем площадь до кластеризации. Логотип на серой обложке
    // занимает не больше 8% видимых пикселей. В тёмном поле учитываем и относительную цветность.
    private fun hasColorField(points: List<Rgb>): Boolean {
        var colored = 0
        var field = 0
        for (p in points) {
            val x = Oklch.of(p)
            if (x.l < 0.15) continue
            if (x.c >= 0.025 && ++colored > points.size * 0.08) return true
            val aboveCutoff = if (x.l >= 0.45) x.c > 0.04 else darkField(x)
            if (aboveCutoff && ++field * 2 > points.size) return true
        }
        return false
    }

    private fun kmeans(pixels: IntArray): List<Cluster> {
        val pts = pixels.filter { (it ushr 24) > ALPHA_MIN }.map { Rgb.ofPixel(it) }
        if (!hasColorField(pts)) return emptyList()
        val step = max(1, pts.size / K)
        val centers = (0 until min(K, pts.size)).map { pts[it * step] }.distinct().toMutableList()
        // На обложке с разделителями равномерный шаг может попасть только в серый.
        // Взамен дубликата берём самый далёкий от ближайшего центра реальный пиксель.
        while (centers.size < K) {
            val next = pts.maxBy { point -> centers.minOf { dist(point, it) } }
            if (next in centers) break
            centers.add(next)
        }
        if (centers.size == 1) return listOf(Cluster(centers.single(), 1.0))
        val assign = IntArray(pts.size)
        repeat(ITERATIONS) {
            for ((n, p) in pts.withIndex()) {
                var best = 0
                var bestD = Double.POSITIVE_INFINITY
                for ((j, c) in centers.withIndex()) {
                    val d = dist(p, c)
                    if (d < bestD) {
                        bestD = d
                        best = j
                    }
                }
                assign[n] = best
            }
            val sums = Array(centers.size) { DoubleArray(3) }
            val counts = IntArray(centers.size)
            for ((n, p) in pts.withIndex()) {
                val j = assign[n]
                counts[j] += 1
                sums[j][0] += p.r
                sums[j][1] += p.g
                sums[j][2] += p.b
            }
            for (j in centers.indices) {
                if (counts[j] == 0) continue
                val n = counts[j].toDouble()
                centers[j] = Rgb(roundHalfAway(sums[j][0] / n), roundHalfAway(sums[j][1] / n), roundHalfAway(sums[j][2] / n))
            }
        }
        val counts = IntArray(centers.size)
        for (a in assign) counts[a] += 1
        return centers.indices.filter { counts[it] > 0 }.map { Cluster(centers[it], counts[it].toDouble() / pts.size) }
    }

    private fun roundHalfAway(v: Double): Double = if (v < 0) -kotlin.math.floor(abs(v) + 0.5) else kotlin.math.floor(v + 0.5)

    /** Акцент обложки по пикселям ARGB уменьшенной картинки или null (почти серая / чёрно-белая). */
    fun pick(pixels: IntArray): Rgb? = roles(pixels).accent

    /** Как theme.svelte.ts, для фона плеера берём основной цвет, если для акцента обложка темновата. */
    internal fun forPlayer(pixels: IntArray): Rgb? = roles(pixels).let { it.accent ?: it.base }

    internal data class Roles(val accent: Rgb?, val base: Rgb?)
    internal fun roles(pixels: IntArray): Roles {
        var best: Rgb? = null
        var bestScore = 0.0
        var base: Rgb? = null
        var baseShare = 0.0
        for (cluster in kmeans(pixels)) {
            val (s, l) = sl(cluster.color)
            if (l in 0.06..0.94 && s >= 0.12 && cluster.share > baseShare) {
                base = cluster.color
                baseShare = cluster.share
            }
            if (l < L_MIN || l > L_MAX || s < S_MIN) continue
            val score = s * sqrt(cluster.share)
            if (score > bestScore) {
                bestScore = score
                best = cluster.color
            }
        }
        return Roles(best, base)
    }
}

/** Цвета итогов: фон — градиент от [bg] к [bg2], акцент, текст на акценте и основной текст. */
data class RecapColors(val bg: Rgb, val bg2: Rgb, val accent: Rgb, val accentInk: Rgb, val ink: Rgb) {
    companion object {
        // нет обложки или она серая — спокойный сине-фиолетовый
        private const val NEUTRAL_C = 0.05
        private const val NEUTRAL_H = 280.0
        private const val GREY = 0.02
        private const val MAX_BG_CHROMA = 0.11
        private const val MIN_ACCENT_CHROMA = 0.09
        private const val MAX_ACCENT_CHROMA = 0.17
        private const val BG2_HUE_SHIFT = 30.0
        private const val HUE_TURN = 360.0

        /** Как ПК `recapColors`: тёмный фон оттенка обложки, светлый акцент, белый текст. */
        fun from(cover: Rgb?): RecapColors {
            val src = cover?.takeIf { it.valid }?.let { Oklch.of(it) }?.takeIf { it.c > GREY }
            val h = src?.h ?: NEUTRAL_H
            val c = src?.c ?: NEUTRAL_C
            val bgC = min(c, MAX_BG_CHROMA)
            val accentC = max(MIN_ACCENT_CHROMA, min(c, MAX_ACCENT_CHROMA))
            return RecapColors(
                bg = Oklch.rgb(Lch(0.27, bgC, h)),
                bg2 = Oklch.rgb(Lch(0.15, bgC * 0.7, (h + BG2_HUE_SHIFT) % HUE_TURN)),
                accent = Oklch.rgb(Lch(0.8, accentC, h)),
                accentInk = Oklch.rgb(Lch(0.22, min(accentC, 0.06), h)),
                ink = Rgb(246, 246, 248),
            )
        }
    }
}
