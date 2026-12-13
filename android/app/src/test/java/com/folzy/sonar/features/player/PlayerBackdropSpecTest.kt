package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class PlayerBackdropSpecTest {
    // зеркало iOS: FullPlayerView.swift — largeBlurStart, largeBlurBottom, largeBlurRadius, largeShade
    @Test
    fun matchesIos() {
        assertEquals(0.58f, PlayerBackdropSpec.blurStart)
        assertEquals(0.85f, PlayerBackdropSpec.blurBottom)
        assertEquals(22, PlayerBackdropSpec.blurRadiusDp)
        assertEquals(0.8f, PlayerBackdropSpec.shade)
    }

    @Test
    fun valuesAreInRange() {
        assertTrue(PlayerBackdropSpec.blurStart > 0f && PlayerBackdropSpec.blurStart < 1f)
        assertTrue(PlayerBackdropSpec.blurBottom > 0f && PlayerBackdropSpec.blurBottom <= 1f)
        assertTrue(PlayerBackdropSpec.shade > 0f && PlayerBackdropSpec.shade <= 1f)
    }

    @Test
    fun withoutBlurShadeIsStronger() {
        assertEquals(PlayerBackdropSpec.shade, PlayerBackdropSpec.shadeFor(blurSupported = true))
        assertTrue(PlayerBackdropSpec.shadeFor(blurSupported = false) > PlayerBackdropSpec.shade)
        assertTrue(PlayerBackdropSpec.shadeFor(blurSupported = false) <= 1f)
    }
}
