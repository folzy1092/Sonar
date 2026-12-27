package com.folzy.sonar.ui.theme

import android.content.SharedPreferences
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.library.LibraryAnchor
import com.folzy.sonar.features.library.TrackListLogic
import com.folzy.sonar.features.library.libraryAnchor
import com.folzy.sonar.ui.format.formatDuration
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class LibraryDensityTest {
    @Test
    fun remembersDensityIndependentlyOfStyleAndFallsBackForOldSettings() {
        val values = mutableMapOf<String, Any>("look.type_grid" to true, "player.surface_opacity" to 35)
        val before = values.toMap()
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putString" -> proxy.also { values[args[0] as String] = args[1] as String }
                "apply" -> null
                else -> error(method.name)
            }
        }
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> (values[args[0] as String] ?: args[1]) as String?
                "edit" -> editor
                else -> error(method.name)
            }
        } as SharedPreferences
        val setting = LibraryDensitySetting(prefs)
        assertEquals(LibraryDensity.Normal, setting.choice)
        for (choice in LibraryDensity.entries) {
            setting.select(choice)
            assertEquals(choice, LibraryDensitySetting(prefs).choice)
            assertEquals(before + ("look.library_density" to choice.id), values)
        }
        values["look.library_density"] = "future"
        assertEquals(LibraryDensity.Normal, LibraryDensitySetting(prefs).choice)
        values["look.library_density"] = true
        assertEquals(LibraryDensity.Normal, LibraryDensitySetting(prefs).choice)
    }

    @Test
    fun onlyWhitespaceAndCoverSizeChangeWithDensity() {
        assertEquals(listOf(48.dp, 56.dp, 72.dp), LibraryDensity.entries.map { it.rowHeight })
        for (choice in LibraryDensity.entries) {
            assertTrue(choice.rowHeight >= TrackRowStyle.menuTarget)
            assertTrue(choice.cover < choice.rowHeight)
        }
        assertEquals(48.dp, TrackRowStyle.menuTarget)
        assertEquals(20.dp, TrackRowStyle.menuIcon)
        assertFalse(TrackRowStyle.stacked(1f))
        assertTrue(TrackRowStyle.stacked(2f))
        assertEquals("tnum", TrackRowStyle.duration.fontFeatureSettings)
        assertEquals("101:09", formatDuration(6_069_000))
    }

    @Test
    fun keepsTheSameOccurrenceAndClampsOffsetWhenAShorterRowWouldDisappear() {
        val first = Track("ym:1", "Второй куплет", "Исполнитель")
        val other = Track("ym:2", "Auf der Suche nach einer viel längeren Albumversion", "Künstler")
        val keys = TrackListLogic.keys(listOf(first, other, first))
        assertEquals(LibraryAnchor(4, 47), libraryAnchor(keys, "ym:1#2", 69, 48))
        assertEquals(LibraryAnchor(4, 30), libraryAnchor(keys, "ym:1#2", 30, 72))
        assertEquals(LibraryAnchor(3, 4), libraryAnchor(keys.drop(1), "ym:1#2", 4, 96))
        assertEquals(LibraryAnchor(5, 47), libraryAnchor(keys, "ym:1#2", 69, 48, showDownloads = true))
        assertNull(libraryAnchor(keys, "download-summary", 140, 48, showDownloads = true))
        assertNull(libraryAnchor(keys, "header", 140, 48))
        assertNull(libraryAnchor(keys, "gap", 1, 48))
        assertNull(libraryAnchor(keys, "ym:3", 5, 48))
        assertNull(libraryAnchor(emptyList(), null, 0, 48))
    }
}
