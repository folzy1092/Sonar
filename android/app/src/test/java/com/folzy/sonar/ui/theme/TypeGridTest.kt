package com.folzy.sonar.ui.theme

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class TypeGridTest {
    @Test
    fun restoresOnlyLocalChoiceWithoutChangingPlayerMaterial() {
        val values = mutableMapOf<String, Any>("player.surface_material" to "matte", "player.surface_opacity" to 35)
        val before = values.toMap()
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putBoolean" -> proxy.also { values[args[0] as String] = args[1] as Boolean }
                "apply" -> null
                else -> error(method.name)
            }
        }
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getBoolean" -> (values[args[0] as String] ?: args[1]) as Boolean
                "edit" -> editor
                else -> error(method.name)
            }
        } as SharedPreferences
        val choice = TypeGridSetting(prefs)
        assertFalse(choice.enabled)
        choice.select(true)
        assertTrue(choice.enabled)
        val restored = TypeGridSetting(prefs)
        assertTrue(restored.enabled)
        restored.select(false)
        assertFalse(TypeGridSetting(prefs).enabled)
        assertEquals(before + ("look.type_grid" to false), values)
        values["look.type_grid"] = "unknown"
        assertFalse(TypeGridSetting(prefs).enabled)
    }

    @Test
    fun threeCoversOnPhoneOrTwoAtLargeTextFitTheirActualContainer() {
        assertEquals(3, TypeGrid.columns(320f, 1f))
        assertEquals(2, TypeGrid.columns(320f, 2f))
        for (available in listOf(0f, 100f, 244f, 280f, 320f, 480f, 680f, 968f, 1360f)) {
            for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
                val n = TypeGrid.columns(available, scale)
                val side = TypeGrid.tileSize(available, scale)
                assertTrue(n >= 1 && side >= 0f)
                assertTrue(n * side + (n - 1) * TypeGrid.tileGap.value <= available + 0.01f)
            }
        }
    }

    @Test
    fun compactQueueKeepsTouchTargetAndLargeTextUsesSystemScale() {
        val row = TypeGrid.rowMinHeight.value
        assertTrue(row in 48f..<56f)
        assertTrue(TypeGrid.rowCover.value < row)
        assertTrue((480f / row).toInt() > (480f / 56f).toInt())
        assertTrue(TypeGrid.titleSize(304f, 1f) > 22f)
        assertTrue(TypeGrid.titleSize(500f, 1f) > TypeGrid.titleSize(304f, 1f))
        assertTrue(TypeGrid.titleSize(304f, 2f) * 2f > TypeGrid.titleSize(304f, 1f))
    }
}
