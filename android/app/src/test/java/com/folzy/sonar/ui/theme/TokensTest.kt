package com.folzy.sonar.ui.theme

import androidx.compose.ui.text.font.FontWeight
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

// Значения — как в ios/Sonar/DesignSystem/Tokens.swift (менять в обоих местах).
class TokensTest {
    @Test
    fun spacingScaleMatchesIos() {
        val actual = listOf(Sp.s1, Sp.s2, Sp.s3, Sp.s4, Sp.s5, Sp.s6, Sp.s7, Sp.s8).map { it.value }
        assertEquals(listOf(4f, 8f, 12f, 16f, 24f, 32f, 48f, 64f), actual)
    }

    @Test
    fun screenGutterIsTwenty() {
        assertEquals(20f, Sp.gutter.value)
    }

    @Test
    fun controlHeightsMatchIos() {
        assertEquals(listOf(32f, 40f, 48f), listOf(Ctl.s, Ctl.m, Ctl.l).map { it.value })
    }

    @Test
    fun typeScaleSizesMatchIos() {
        val sizes = TypeScale.entries.associateWith { it.size }
        assertEquals(
            mapOf(
                TypeScale.display to 28f, TypeScale.h2 to 24f, TypeScale.sub to 20f,
                TypeScale.body to 16f, TypeScale.small to 14f, TypeScale.meta to 12f,
            ),
            sizes,
        )
    }

    @Test
    fun typeScaleWeightsMatchIos() {
        assertEquals(FontWeight.Bold, TypeScale.display.weight)
        assertEquals(FontWeight.SemiBold, TypeScale.h2.weight)
        assertEquals(FontWeight.SemiBold, TypeScale.sub.weight)
        assertEquals(FontWeight.Normal, TypeScale.body.weight)
        assertEquals(FontWeight.Normal, TypeScale.small.weight)
        assertEquals(FontWeight.Normal, TypeScale.meta.weight)
    }

    @Test
    fun typeStyleUsesScalableSpUnits() {
        val style = TypeScale.body.style()
        assertEquals(16f, style.fontSize.value)
        assertEquals(androidx.compose.ui.unit.TextUnitType.Sp, style.fontSize.type)
    }

    @Test
    fun monoStyleTurnsOnTabularDigits() {
        assertEquals("tnum", TypeScale.meta.style(mono = true).fontFeatureSettings)
        assertNull(TypeScale.meta.style().fontFeatureSettings)
    }

    @Test
    fun styleWeightOverridesScaleWeight() {
        assertEquals(FontWeight.Medium, TypeScale.body.style(weight = FontWeight.Medium).fontWeight)
    }
}
