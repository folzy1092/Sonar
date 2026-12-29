package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class PlayerBackdropSpecTest {
    // зеркало iOS: FullPlayerView.swift — largeBlurStart, largeMidAt, largeBlurMid, largeBlurBottom, largeBlurRadius,
    // largeShadeMid, largeShade
    @Test
    fun matchesIos() {
        assertEquals(0.40f, PlayerBackdropSpec.blurStart)
        assertEquals(0.58f, PlayerBackdropSpec.midAt)
        assertEquals(0.6f, PlayerBackdropSpec.blurMid)
        assertEquals(0.95f, PlayerBackdropSpec.blurBottom)
        assertEquals(28, PlayerBackdropSpec.blurRadiusDp)
        assertEquals(0.65f, PlayerBackdropSpec.shadeMid)
        assertEquals(0.9f, PlayerBackdropSpec.shade)
    }

    @Test
    fun valuesAreInRange() {
        assertTrue(PlayerBackdropSpec.blurStart > 0f && PlayerBackdropSpec.blurStart < PlayerBackdropSpec.midAt)
        assertTrue(PlayerBackdropSpec.midAt < 1f)
        assertTrue(PlayerBackdropSpec.blurMid in 0f..PlayerBackdropSpec.blurBottom)
        assertTrue(PlayerBackdropSpec.shadeMid in 0f..PlayerBackdropSpec.shade)
        assertTrue(PlayerBackdropSpec.blurBottom > 0f && PlayerBackdropSpec.blurBottom <= 1f)
        assertTrue(PlayerBackdropSpec.shade > 0f && PlayerBackdropSpec.shade <= 1f)
    }

    @Test
    fun withoutBlurShadeIsStronger() {
        assertEquals(PlayerBackdropSpec.shade, PlayerBackdropSpec.shadeFor(blurSupported = true))
        assertTrue(PlayerBackdropSpec.shadeFor(blurSupported = false) > PlayerBackdropSpec.shade)
        assertEquals(PlayerBackdropSpec.shadeMid, PlayerBackdropSpec.shadeMidFor(blurSupported = true))
        assertTrue(PlayerBackdropSpec.shadeMidFor(blurSupported = false) > PlayerBackdropSpec.shadeMid)
        assertTrue(PlayerBackdropSpec.shadeFor(blurSupported = false) <= 1f)
    }
}
