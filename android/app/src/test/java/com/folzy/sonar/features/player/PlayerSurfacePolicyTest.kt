package com.folzy.sonar.features.player

import com.folzy.sonar.core.stats.Rgb
import kotlin.math.pow
import org.junit.Test
import androidx.compose.ui.graphics.toArgb
import com.folzy.sonar.ui.theme.ThemeTokens
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PlayerSurfacePolicyTest {
    private fun luminance(c: Rgb): Double {
        fun linear(v: Double): Double = (v / 255).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * linear(c.r) + 0.7152 * linear(c.g) + 0.0722 * linear(c.b)
    }
    private fun contrast(a: Rgb, b: Rgb): Double =
        (maxOf(luminance(a), luminance(b)) + 0.05) / (minOf(luminance(a), luminance(b)) + 0.05)

    @Test fun defaultsAndOnlyTwoPersistedModes() {
        assertEquals(listOf("matte", "glass"), PlayerMaterial.entries.map { it.raw })
        val fallback = PlayerSurfaceSpec.read("invalid", null)
        assertEquals(PlayerMaterial.Matte, fallback.material)
        assertEquals(35, fallback.opacity)
        assertFalse(fallback.showsOpacity)
        assertEquals(PlayerSurfaceRender.Solid, fallback.renderer(37, true, PlayerBackdropKind.Artwork))
        assertEquals("player.surface_material", PlayerSurfaceSpec.MATERIAL)
        assertEquals("player.surface_opacity", PlayerSurfaceSpec.OPACITY)
    }

    @Test fun glassOnlyOpacityAndSafeFallbacks() {
        val glass = PlayerSurfaceSpec.read("glass", 2)
        assertEquals(5, glass.opacity)
        assertEquals(100, PlayerSurfaceSpec.read("glass", 101).opacity)
        assertTrue(glass.showsOpacity)
        assertEquals(PlayerSurfaceRender.Translucent, glass.renderer(30, true, PlayerBackdropKind.Artwork))
        assertEquals(PlayerSurfaceRender.Translucent, glass.renderer(31, false, PlayerBackdropKind.Artwork))
        assertEquals(PlayerSurfaceRender.BlurredArtwork, glass.renderer(31, true, PlayerBackdropKind.Artwork))
        assertEquals(PlayerSurfaceRender.Translucent, glass.renderer(31, true, PlayerBackdropKind.Gradient))
        assertEquals(PlayerSurfaceRender.Translucent, glass.renderer(31, true, PlayerBackdropKind.Dynamic))
        assertEquals(PlayerSurfaceRender.Solid, glass.renderer(31, true, PlayerBackdropKind.Unknown))
        assertEquals(PlayerSurfaceRender.Solid, PlayerSurfaceSpec.read("matte", 5).renderer(37, true, PlayerBackdropKind.Artwork))
    }

    @Test fun oldAndroidNeverNeedsBlurAcrossSavedOpacityRange() {
        for (opacity in 5..100) {
            val glass = PlayerSurfaceSpec.read("glass", opacity)
            assertEquals(opacity, glass.opacity)
            for (sdk in 26..30) {
                for (backdrop in PlayerBackdropKind.entries) {
                    val fallback = if (backdrop == PlayerBackdropKind.Unknown) PlayerSurfaceRender.Solid
                        else PlayerSurfaceRender.Translucent
                    assertEquals(fallback, glass.renderer(sdk, true, backdrop))
                    assertEquals(fallback, glass.renderer(sdk, false, backdrop))
                }
            }
            assertEquals(PlayerSurfaceRender.BlurredArtwork, glass.renderer(31, true, PlayerBackdropKind.Artwork))
        }
    }

    @Test fun knownGradientAndDynamicListShowRealBackgroundAtOpacityStops() {
        val current = ThemeTokens.dark
        val gradient = listOf(Rgb.ofPixel(current.bg.toArgb()), Rgb.ofPixel(current.tint.toArgb()))
        val black = Rgb(0,0,0)
        val white = Rgb(255,255,255)
        val darkInk = Rgb(206,206,206)
        val lightInk = Rgb(53,53,53)
        val knownGuard = PlayerSurfacePolicy.scrimAlpha(gradient, false)
        val dynamicGuard = PlayerSurfacePolicy.scrimAlpha(emptyList(), false)
        assertTrue(knownGuard < dynamicGuard)
        assertTrue(dynamicGuard < 1)
        for (light in listOf(false, true)) {
            val bg = if (light) white else black
            val ink = if (light) lightInk else darkInk
            val guard = PlayerSurfacePolicy.scrimAlpha(emptyList(), light)
            val tint = PlayerSurfacePolicy.tint(Rgb(220,64,18), PlayerSurfaceRole.Mini, light)
            for (page in listOf(black, white, Rgb(255,230,60))) {
                val guarded = PlayerSurfacePolicy.mix(page, bg, guard.toDouble())
                val colors = listOf(0.05, 0.35, 1.0).map { PlayerSurfacePolicy.mix(guarded, tint, it) }
                assertTrue(colors.toSet().size == 3)
                assertTrue(colors.all { PlayerSurfacePolicy.contrast(it, ink) >= 4.5 })
            }
            val bgContribution = listOf(0.05, 0.35, 1.0).map { (1.0-guard)*(1.0-it) }
            assertTrue(bgContribution[0] > bgContribution[1] && bgContribution[1] > 0 && bgContribution[2] == 0.0)
        }
    }

    @Test fun matteFollowsArtworkHueContrastAndNoNeutralFallback() {
        val cold = Rgb(18, 110, 228)
        val warm = Rgb(220, 64, 18)
        for (role in PlayerSurfaceRole.entries) {
            assertNotEquals(PlayerSurfacePolicy.tint(cold, role, false), PlayerSurfacePolicy.tint(warm, role, false))
            for (accent in listOf(cold, warm, Rgb(0, 0, 0), Rgb(255, 255, 255), null)) {
                val dark = PlayerSurfacePolicy.tint(accent, role, false)
                val light = PlayerSurfacePolicy.tint(accent, role, true)
                assertTrue(maxOf(dark.r, dark.g, dark.b) - minOf(dark.r, dark.g, dark.b) >= 5)
                assertTrue(contrast(dark, Rgb(245, 245, 245)) >= 4.5)
                assertTrue(contrast(light, Rgb(35, 35, 35)) >= 4.5)
            }
        }
    }

    @Test fun constantBlurAndSharpArtworkBoundary() {
        val side = PlayerSurfacePolicy.SIDE
        val red = Rgb(255, 0, 0)
        val blue = Rgb(0, 0, 255)
        val constant = IntArray(side * side) { red.argb }
        val uniform = PlayerSurfacePolicy.blurredArtwork(constant, red, false)
        assertEquals(1, uniform.toSet().size)
        val sharp = IntArray(side * side) { if (it % side < side / 2) red.argb else blue.argb }
        val blurred = PlayerSurfacePolicy.blurredArtwork(sharp, red, false)
        val row = side / 2 * side
        val x = Rgb.ofPixel(blurred[row + side / 2 - 1])
        val y = Rgb.ofPixel(blurred[row + side / 2])
        assertTrue(x.r > 0 && x.b > 0 && y.r > 0 && y.b > 0)
        assertTrue(kotlin.math.abs(x.r - y.r) < 20)
        assertNotEquals(blurred[row], blurred[row + side - 1])
        assertEquals(side * side, blurred.size)
        assertTrue(blurred.all { it ushr 24 == 255 })
        assertEquals(red.argb, sharp[row])
    }

    @Test fun transparentArtworkAndGlassReadableInBothThemesAtFivePercent() {
        val side = PlayerSurfacePolicy.SIDE
        val colors = listOf(0, Rgb(255, 255, 255).argb, Rgb(0, 0, 0).argb, Rgb(255, 230, 0).argb)
        val pixels = IntArray(side * side) { colors[(it / side / 12).coerceIn(0, 3)] }
        val accent = Rgb(255, 230, 0)
        for (light in listOf(false, true)) {
            val inks = if (light) listOf(Rgb(35, 35, 35)) else listOf(Rgb(245, 245, 245), Rgb(206, 206, 206))
            val texture = PlayerSurfacePolicy.blurredArtwork(pixels, accent, light)
            for (role in PlayerSurfaceRole.entries) {
                val tint = PlayerSurfacePolicy.tint(accent, role, light)
                for (p in texture) {
                    val art = Rgb.ofPixel(p)
                    for (opacity in listOf(0.05, 0.35, 1.0)) {
                        val composite = Rgb(art.r * (1-opacity) + tint.r * opacity,
                            art.g * (1-opacity) + tint.g * opacity, art.b * (1-opacity) + tint.b * opacity)
                        assertTrue(inks.all { contrast(composite, it) >= 4.5 })
                    }
                }
            }
        }
    }
}
