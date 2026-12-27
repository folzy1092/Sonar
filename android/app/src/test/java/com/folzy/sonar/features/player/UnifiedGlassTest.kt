package com.folzy.sonar.features.player

import org.junit.Test
import kotlin.test.*

class UnifiedGlassTest {
    @Test fun matteDefaultAndLegacyOwnerValuesSurvive() {
        val fresh = PlayerSurfaceSpec.unified(null, null, null, null, null)
        assertFalse(fresh.showsOpacity); assertEquals(80, fresh.opacity)
        assertEquals(.92f, fresh.chromeFadeAlpha)
        assertEquals(35, PlayerSurfaceSpec.unified(null, null, "glass", null, null).opacity)
        assertEquals(37, PlayerSurfaceSpec.unified(null, null, "glass", 37, null).opacity)
        assertFalse(PlayerSurfaceSpec.unified(false, 15, "glass", 37, null).showsOpacity)
    }
    @Test fun bottomFadeFollowsTheChosenOpacityAndDoesNotMaskTransparentChrome() {
        for (percent in listOf(5,15,37,100)) {
            val glass = PlayerSurfaceSpec.unified(true, percent, "matte", 100, null)
            assertEquals(percent,glass.opacity)
            assertEquals(.92f * percent / 100f, glass.chromeFadeAlpha, .0001f)
            assertEquals(.92f, glass.copy(material = PlayerMaterial.Matte).chromeFadeAlpha)
        }
    }
    @Test fun explicitNoBlurHasRealRenderingEffectAndRetainsReadabilityFallback() {
        val c = PlayerSurfaceSpec.unified(true, 15, null, null, "no_blur")
        assertEquals(PlayerSurfaceRender.Translucent,c.renderer(35,true,PlayerBackdropKind.Artwork))
        assertEquals(PlayerSurfaceRender.Solid,c.renderer(35,true,PlayerBackdropKind.Unknown))
        assertEquals(PlayerSurfaceRender.Translucent,c.copy(finish=GlassFinish.Ultra).renderer(30,true,PlayerBackdropKind.Artwork))
        assertEquals(PlayerSurfaceRender.BlurredArtwork,c.copy(finish=GlassFinish.Ultra).renderer(35,true,PlayerBackdropKind.Artwork))
        assertTrue(c.copy(finish=GlassFinish.Balanced).tintAlpha > c.tintAlpha)
    }
}
