package com.folzy.sonar.features.player

import com.folzy.sonar.core.stats.CoverAccent
import com.folzy.sonar.core.stats.Lch
import com.folzy.sonar.core.stats.Oklch
import com.folzy.sonar.core.stats.Rgb
import kotlin.math.roundToInt
import kotlin.math.pow

internal enum class PlayerMaterial(val raw: String) {
    Matte("matte"), Glass("glass");
    companion object {
        fun stored(raw: String?): PlayerMaterial = entries.firstOrNull { it.raw == raw } ?: Matte
    }
}

/** Internal renderer choices, not additional user selectable materials. */
internal enum class PlayerBackdropKind { Unknown, Artwork, Gradient, Dynamic }
internal enum class PlayerSurfaceRender { Solid, BlurredArtwork, Translucent }

internal data class PlayerSurfaceSpec(val material: PlayerMaterial, val opacity: Int) {
    companion object {
        const val MATERIAL = "player.surface_material"
        const val OPACITY = "player.surface_opacity"
        const val DEFAULT_OPACITY = 35
        const val MIN_OPACITY = 5
        const val MAX_OPACITY = 100
        const val GLASS_MIN_SDK = 31
        val OPACITY_STOPS = (MIN_OPACITY..MAX_OPACITY step 5).toList()
        fun read(material: String?, opacity: Int?) = PlayerSurfaceSpec(
            PlayerMaterial.stored(material), (opacity ?: DEFAULT_OPACITY).coerceIn(MIN_OPACITY, MAX_OPACITY),
        )
    }
    // Позиция ручки не меняет уже сохранённый процент до первого движения.
    val opacityIndex: Int get() = OPACITY_STOPS.indices.minBy { kotlin.math.abs(OPACITY_STOPS[it] - opacity) }
    val showsOpacity: Boolean get() = material == PlayerMaterial.Glass
    fun renderer(sdk: Int, artworkReady: Boolean, backdrop: PlayerBackdropKind): PlayerSurfaceRender =
        when {
            !showsOpacity || backdrop == PlayerBackdropKind.Unknown -> PlayerSurfaceRender.Solid
            backdrop == PlayerBackdropKind.Artwork && sdk >= GLASS_MIN_SDK && artworkReady -> PlayerSurfaceRender.BlurredArtwork
            else -> PlayerSurfaceRender.Translucent
        }
}

internal enum class PlayerSurfaceRole(val darkL: Double, val lightL: Double) {
    Context(0.39, 0.87), Controls(0.33, 0.86), Next(0.38, 0.87),
    Mini(0.35, 0.88), Queue(0.30, 0.89),
}

internal object PlayerSurfacePolicy {
    const val SIDE = 48
    private const val MONO_CHROMA = 0.035
    private val lightLabel = Rgb(53, 53, 53)
    private val darkLabel = Rgb(206, 206, 206)

    fun secondaryInk(light: Boolean): Rgb = if (light) lightLabel else darkLabel

    fun mix(background: Rgb, foreground: Rgb, alpha: Double) = Rgb(
        background.r * (1 - alpha) + foreground.r * alpha,
        background.g * (1 - alpha) + foreground.g * alpha,
        background.b * (1 - alpha) + foreground.b * alpha,
    )

    private fun luminance(rgb: Rgb): Double {
        fun linear(v: Double) = (v / 255).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * linear(rgb.r) + 0.7152 * linear(rgb.g) + 0.0722 * linear(rgb.b)
    }

    fun contrast(a: Rgb, b: Rgb): Double = (maxOf(luminance(a), luminance(b)) + 0.05) /
        (minOf(luminance(a), luminance(b)) + 0.05)

    /**
     * Independent black/white contrast scrim. Gradient backgrounds are bounded by their real
     * per-channel extrema; dynamic content is bounded by black/white (worst case). The user's
     * tint opacity is applied separately, so a 5% selection never makes foreground unreadable.
     */
    fun scrimAlpha(backgrounds: List<Rgb>, light: Boolean): Float {
        val ink = secondaryInk(light)
        val guard = if (light) Rgb(255, 255, 255) else Rgb(0, 0, 0)
        val worst = if (backgrounds.isEmpty()) {
            if (light) Rgb(0, 0, 0) else Rgb(255, 255, 255)
        } else if (light) {
            Rgb(backgrounds.minOf { it.r }, backgrounds.minOf { it.g }, backgrounds.minOf { it.b })
        } else {
            Rgb(backgrounds.maxOf { it.r }, backgrounds.maxOf { it.g }, backgrounds.maxOf { it.b })
        }
        // At least 12% to keep the visual material across the palette. The threshold is
        // slightly higher than WCAG to leave headroom for composited secondary inks.
        return (12..100).first { contrast(mix(worst, guard, it / 100.0), ink) >= 4.7 } / 100f
    }

    /** Same accent extractor/OKLCH gamut handling as existing cover palette. No neutral gray fallback. */
    fun tint(accent: Rgb?, role: PlayerSurfaceRole, light: Boolean): Rgb {
        // Площадь уже проверена в CoverAccent.forPlayer. Не гасим тёмное поле повторным порогом.
        val lch = accent?.takeIf { it.valid }?.let(Oklch::of)
            ?.takeIf { it.c >= MONO_CHROMA || CoverAccent.darkField(it) }
        val hue = lch?.h ?: 255.0
        val chroma = (lch?.c ?: 0.070).coerceIn(0.055, 0.12)
        return Oklch.rgb(Lch(if (light) role.lightL else role.darkL, chroma, hue))
    }

    /**
     * Blur small artwork into a single bounded texture using separable three-pass box blur.
     * Fill transparent pixels before filtering; then remap the whole texture to a readable
     * luminance band so white/black ink remains readable even with a 5% tint.
     * Pure function, called only off the main thread.
     */
    fun blurredArtwork(pixels: IntArray, accent: Rgb?, light: Boolean): IntArray {
        require(pixels.size == SIDE * SIDE)
        val fallback = tint(accent, PlayerSurfaceRole.Context, light)
        var a = IntArray(pixels.size) { i -> if (pixels[i] ushr 24 > 128) pixels[i] else fallback.argb }
        var b = IntArray(a.size)
        fun channel(pixel: Int, shift: Int) = (pixel ushr shift) and 255
        fun color(r: Int, g: Int, blue: Int) = -0x1000000 or (r shl 16) or (g shl 8) or blue
        fun pass(horizontal: Boolean) {
            val radius = 4
            val n = 2 * radius + 1
            for (y in 0 until SIDE) for (x in 0 until SIDE) {
                var r = 0; var g = 0; var blue = 0
                for (offset in -radius..radius) {
                    val sx = if (horizontal) (x + offset).coerceIn(0, SIDE - 1) else x
                    val sy = if (horizontal) y else (y + offset).coerceIn(0, SIDE - 1)
                    val value = a[sy * SIDE + sx]
                    r += channel(value, 16); g += channel(value, 8); blue += channel(value, 0)
                }
                b[y * SIDE + x] = color(r / n, g / n, blue / n)
            }
            val old = a; a = b; b = old
        }
        repeat(3) { pass(true); pass(false) }
        fun readable(value: Int, base: Double): Int {
            val leveled = if (light) 172 + value * 0.31 else value * 0.28
            return (leveled * 0.80 + base * 0.20).roundToInt().coerceIn(0, 255)
        }
        return IntArray(a.size) { i ->
            color(readable(channel(a[i], 16), fallback.r), readable(channel(a[i], 8), fallback.g), readable(channel(a[i], 0), fallback.b))
        }
    }
}
