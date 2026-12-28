package com.folzy.sonar.features.settings

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.*
import org.junit.Test

class SavedStylesTest {
    @Test fun savesAndRestoresNamedSurfaces() {
        val axes = buildJsonObject { put("surface", "echo"); put("font", "Future") }
        val first = SavedStyles.make("  ", "Style 1", axes, emptyList())
        assertEquals("Style 1", first.name)
        assertEquals("echo", first.surface)
        assertTrue(first.key.matches(Regex("custom:[a-z0-9]{6}")))
        val next = SavedStyles.make("a".repeat(44), "Style 2", axes, listOf(first))
        assertEquals(40, next.name.length)
        assertEquals(listOf(first, next), SavedStyles.decode(SavedStyles.encode(listOf(first, next, first))))
        assertEquals("monolith", SavedStyles.surface("sonar"))
    }
    @Test fun corruptItemsDoNotEraseOtherStyles() {
        assertTrue(SavedStyles.decode("bad").isEmpty())
        val style = SavedStyles.decode("""[null,{"name":"  "},{"id":"x","name":" A ","axes":{"surface":"later"}}]""").single()
        assertEquals("classic", style.surface)
        assertEquals("A", style.name)
        assertEquals(JsonPrimitive("later"), style.axes["surface"])
    }
}
