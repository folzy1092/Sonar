package com.folzy.sonar.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import com.folzy.sonar.core.stats.Lch
import com.folzy.sonar.core.stats.Oklch
import com.folzy.sonar.core.stats.Rgb
import kotlin.math.min

/** Named surface constants shared with ios/Sonar/DesignSystem/Palette.swift (dark/light). */
private data class Formula(val bg: Double, val bgC: Double, val bgMax: Double, val s1: Double, val s2: Double,
    val s3: Double, val sC: Double, val sMax: Double, val bd: Double, val bdC: Double, val bdMax: Double,
    val text: Double, val t2: Double, val t3: Double, val accent: Double, val accentMax: Double, val soft: Double)

private val darkSurface = mapOf(
    "classic" to Formula(0.165, 0.42, 0.035, 0.205, 0.25, 0.29, 0.42, 0.04, 0.27, 0.42, 0.035, 0.97, 0.76, 0.66, 0.8, 0.2, 0.16),
    "echo" to Formula(0.135, 0.22, 0.028, 0.178, 0.218, 0.262, 0.28, 0.034, 0.31, 0.32, 0.05, 0.97, 0.8, 0.65, 0.79, 0.19, 0.22),
    "signal" to Formula(0.15, 0.4, 0.06, 0.195, 0.24, 0.285, 0.45, 0.065, 0.3, 0.45, 0.07, 0.97, 0.82, 0.68, 0.8, 0.2, 0.18),
    "edge" to Formula(0.12, 0.2, 0.025, 0.165, 0.205, 0.25, 0.25, 0.03, 0.36, 0.35, 0.06, 0.975, 0.8, 0.65, 0.8, 0.2, 0.16),
    "tactile" to Formula(0.17, 0.15, 0.022, 0.215, 0.255, 0.305, 0.18, 0.026, 0.34, 0.2, 0.03, 0.965, 0.8, 0.68, 0.82, 0.2, 0.35),
    "monolith" to Formula(0.1, 0.0, 0.0, 0.145, 0.185, 0.23, 0.0, 0.0, 0.27, 0.0, 0.0, 0.98, 0.76, 0.62, 0.78, 0.2, 0.2),
)

private val lightSurface = mapOf(
    "classic" to Formula(0.985, 0.17, 0.012, 0.952, 0.915, 0.88, 0.21, 0.02, 0.87, 0.2, 0.02, 0.19, 0.42, 0.5, 0.5, 0.2, 0.14),
    "echo" to Formula(0.975, 0.1, 0.012, 0.955, 0.93, 0.905, 0.12, 0.016, 0.86, 0.15, 0.02, 0.18, 0.4, 0.52, 0.55, 0.18, 0.16),
    "signal" to Formula(0.965, 0.2, 0.03, 0.945, 0.915, 0.885, 0.22, 0.032, 0.86, 0.25, 0.035, 0.18, 0.4, 0.52, 0.55, 0.19, 0.14),
    "edge" to Formula(0.985, 0.08, 0.01, 0.965, 0.94, 0.91, 0.1, 0.012, 0.82, 0.15, 0.02, 0.17, 0.4, 0.52, 0.55, 0.19, 0.14),
    "tactile" to Formula(0.955, 0.08, 0.01, 0.935, 0.91, 0.88, 0.1, 0.012, 0.84, 0.1, 0.014, 0.18, 0.4, 0.5, 0.54, 0.18, 0.22),
    "monolith" to Formula(0.985, 0.0, 0.0, 0.965, 0.94, 0.91, 0.0, 0.0, 0.88, 0.0, 0.0, 0.16, 0.42, 0.52, 0.54, 0.19, 0.14),
)

internal fun mobileTokens(light: Boolean, preset: String, style: String, tint: String, strength: String,
                          artwork: Rgb? = null, field: Rgb? = null): ThemeTokens {
    val k = (if (light) lightSurface else darkSurface).getValue(style)
    val raw = artwork ?: mobileSwatches[preset]?.let { Rgb.ofPixel(it.toArgb()) }
    val a = raw?.let(Oklch::of) ?: Lch(0.0, 0.0, 0.0)
    val mono = a.c < .025 && !(artwork != null && a.l >= .15 && a.l < .45 && a.c > (a.l * .08).coerceIn(.015,.03))
    val c = if (mono) 0.0 else a.c
    val b = if (tint == "duo" && artwork != null && !mono) field?.let(Oklch::of) ?: a else a
    val sc = if (mono) 0.0 else b.c
    val gray = style == "monolith"
    val plain = mono || tint == "calm" || gray
    val weight = if (artwork == null) 1.0 else when(strength) { "weak" -> .8; "strong" -> 1.3; else -> 1.0 }
    fun ok(l: Double, chroma: Double, hue: Double = b.h) = Color(Oklch.rgb(Lch(l, chroma, hue)).argb)
    fun surface(l: Double, m: Double, cap: Double) = ok(l, min(sc * m, cap) * weight)
    fun text(l: Double, m: Double, cap: Double) = ok(l, if (gray) 0.0 else min(sc * m, cap))
    val tk = if (tint == "calm") 1.0 else 1.8
    val accent = if (mono) ok(if(light) .22 else .95, 0.0) else ok(k.accent,min(c,k.accentMax),a.h)
    val ink = if (accent.luminance() > .179f) Color.Black else Color.White
    val amoled = !light && artwork == null && preset == "amoled"
    val s3=if (amoled) Color(0xFF18181B) else surface(k.s3,k.sC,k.sMax)
    return ThemeTokens.dark.copy(
        bg = if (amoled) Color.Black else surface(k.bg,k.bgC,k.bgMax),
        s0 = if (amoled) Color.Black else surface((k.bg+k.s1)/2,k.sC,k.sMax),
        s1 = if (amoled) Color(0xFF070708) else surface(k.s1,k.sC,k.sMax),
        s2 = if (amoled) Color(0xFF0E0E10) else surface(k.s2,k.sC,k.sMax), s3 = s3,
        border = surface(k.bd,k.bdC,k.bdMax), text=text(k.text,.03,.008), t2=text(k.t2,.06*tk,.014*tk),
        t3=text(k.t3,.08*tk,.018*tk), accent=accent, ink=ink, tint=surface(if (light) .93 else .2,
            if (gray) 0.0 else if(light) .3 else .6, if(light) .04 else .09),
        glow=ok(if(mono || light) .7 else .62, min(c,.2),a.h),
        track=if(style=="signal") surface(if(light) .82 else .42,.4,.06) else s3,
        softAlpha=if(mono) (if(light) .08f else .12f) else k.soft.toFloat(), mono=mono, light=light,
        wash=if(plain) (if(light) Color.Black else Color.White) else ok(if(light) .3 else .9,min(c*.5,.07),a.h),
        phInk=if(plain) text(k.t3,.08*tk,.018*tk) else ok(if(light) .45 else .78,min(c,k.accentMax)*.8,a.h))
}
