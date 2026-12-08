package com.folzy.sonar.features.library

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/** Имя копии плейлиста: общий пример с ПК и iPhone (`windows/src/lib/playlist-copy.fixture.json`). */
class PlaylistCopyTest {
    private fun fixture(): JsonArray {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val file = File(dir, "windows/src/lib/playlist-copy.fixture.json")
            if (file.exists()) return Json.parseToJsonElement(file.readText()).jsonObject.getValue("copyName").jsonArray
            dir = dir.parentFile
        }
        error("playlist-copy.fixture.json не найден выше ${File("").absolutePath}")
    }

    @Test
    fun `copy names match the shared fixture`() {
        val cases = fixture()
        assertTrue(cases.isNotEmpty())
        for (element in cases) {
            val case: JsonObject = element.jsonObject
            val taken = case.getValue("taken").jsonArray.map { it.jsonPrimitive.content }
            val max = case["max"]?.jsonPrimitive?.int ?: 200
            val name = case.getValue("name").jsonPrimitive.content
            assertEquals(case.getValue("out").jsonPrimitive.content, PlaylistCopy.copyName(name, taken, "копия", max), "имя «$name», занято $taken")
        }
    }

    @Test
    fun `copy of a copy does not grow tails`() {
        assertEquals("Ночь (копия 2)", PlaylistCopy.copyName("Ночь (копия)", listOf("Ночь (копия)")))
    }
}
