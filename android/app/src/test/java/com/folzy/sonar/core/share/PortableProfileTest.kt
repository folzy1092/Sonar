package com.folzy.sonar.core.share

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class PortableProfileTest {
    private val fixture = File("../../shared/studio/portable-profile.json").readText()
    private val disk = mutableMapOf<String, String>()
    private fun layer(id: String = "first") = ProfileLayer(disk::get) { key, value ->
        if (value == null) disk.remove(key) else disk[key] = value
    }.apply { select(id) }

    @Test
    fun windowsProfileSurvivesReviewRestartAndAndroidExportWithoutActivatingExtensions() {
        val preview = assertNotNull(SettingsProfile.readDocument(fixture.byteInputStream()))
        val source = assertNotNull(preview.portable)
        assertEquals("windows", source.platform)
        assertEquals(setOf("audio.eq", "audio.eq_enabled", "audio.eq_presets"), source.applied.keys)
        assertEquals("quiet", source.preserved.getValue("x.future.mode").content)
        assertEquals(JsonPrimitive(true), source.preserved["windows.visualizer"])
        assertEquals(JsonPrimitive(false), source.preserved["appearance.animations"])
        val profile = layer()
        assertTrue(SettingsProfileInbox.offerPreview(SettingsProfileInbox.begin(), preview))
        assertTrue(SettingsProfileInbox.take(preview))
        assertFalse(SettingsProfileInbox.take(preview) { profile.applyPortable(source) })
        assertTrue(disk.isEmpty())
        val confirmed = assertNotNull(SettingsProfile.readDocument(fixture.byteInputStream()))
        assertTrue(SettingsProfileInbox.offerPreview(SettingsProfileInbox.begin(), confirmed))
        assertTrue(SettingsProfileInbox.take(confirmed) { profile.applyPortable(assertNotNull(confirmed.portable)) })
        val restored = layer()
        assertEquals(source.applied, restored.values.value)
        assertEquals(source.preserved, restored.preserved.value)
        assertTrue(layer("other").preserved.value.isEmpty())
        val output = restored.exportPortable(SettingsFileV2.defaults + restored.values.value)
        assertTrue("Ночь [L] (2)" in output)
        assertEquals(source.copy(platform = "android"), SettingsFileV3.decode(output))
        assertFalse("x.future.mode" in SettingsFileV2.encode(restored.values.value))
        assertEquals(source.copy(platform = "ios"), SettingsFileV3.decode(output.replace("\"android\"", "\"ios\"")))
        File("build/reports/portable-profile-android.sonarprefs").apply { parentFile.mkdirs() }.writeText(output)
        restored.drop("audio.eq_enabled")
        val edited = restored.exportPortable(SettingsFileV2.defaults + restored.values.value + ("audio.eq_enabled" to false))
        assertEquals(false, SettingsFileV3.decode(edited)?.applied?.get("audio.eq_enabled"))
        assertEquals(source.preserved, SettingsFileV3.decode(edited)?.preserved)
        restored.clear()
        assertTrue(disk.isEmpty())
    }

    private fun file(entries: String) = """["sonarprefs",3,"ios",[$entries]]"""

    @Test
    fun extensionOnlyFilesAreScopedAndBoundedIncludingTheSixtyFourthKey() {
        val entries = (1..64).joinToString(",") { """["ios.field$it",$it]""" }
        val profile = layer()
        val all = assertNotNull(SettingsFileV3.decode(file(entries)))
        profile.applyPortable(all)
        assertTrue(layer().values.value.isEmpty())
        assertEquals(all.preserved, SettingsFileV3.decode(layer().exportPortable(SettingsFileV2.defaults))?.preserved)
        assertNull(SettingsFileV3.decode(file(entries + """,["ios.other",true]""")))
        val raw = file("""["x.a",-1000000],["android.b",1000000]""")
        assertNotNull(SettingsProfile.readDocument(raw.padEnd(65536).byteInputStream()))
        assertNull(SettingsProfile.readDocument(raw.padEnd(65537).byteInputStream()))
    }

    @Test
    fun malformedKeysAndValuesRejectTheEntireDocumentBeforePreview() {
        for (key in listOf("token", "secret", "pass", "path", "auth", "email", "login", "user", "url", "key", "cookie")) {
            assertNull(SettingsFileV3.decode(file("""["x.$key",true]""")))
        }
        for (row in listOf(
            """["audio.eq_enabled",true]""", """["audio.eq",[0]]""", """["appearance.animations",1]""",
            """["x.mode","file:///home"]""", """["x.other",{}]""", """["x.value",[0]]""",
            """["x.value",1000001]""", """["x.value",1.0]""", """["x.value",null]""",
            """["x.Value",true]""", """["service.open",false]""", """["windows.a","A"]""",
            """["windows.a","123"]""", """["windows.a","abcdefghijklmnopqrstuvwxy"]""",
        )) {
            val json = file("""["audio.eq_enabled",false],""" + row)
            assertNull(SettingsProfile.readDocument(json.byteInputStream()), row)
        }
        assertNull(SettingsFileV3.decode(file("")))
        assertNull(SettingsFileV3.decode(fixture.replace("windows", "other")))
        assertNull(SettingsFileV3.decode(fixture.replace("Ночь [L] (2)", "file:///home")))
        assertNull(SettingsFileV2.decode(fixture))
    }

    @Test fun styleRoundTripAndUndoSurviveRestartAndRejectStaleActions() {
        val profile = layer()
        val classic = assertNotNull(SettingsFileV3.decode(profile.exportPortable(SettingsFileV2.defaults)))
        assertEquals(SettingsFileV3.appearance.associateWith { JsonPrimitive("classic") }, classic.preserved)
        val local = mapOf("player.surface_material" to "glass", "audio.eq_enabled" to false)
        profile.replace(local)
        val windows = assertNotNull(SettingsFileV3.decode(file(
            """["x.appearance_style","sonar"],["x.appearance_surface","monolith"],["audio.eq_enabled",true]""")))
        profile.applyPortable(windows)
        assertEquals(local + ("audio.eq_enabled" to true), profile.values.value)
        val restored = layer()
        assertEquals(windows.preserved, SettingsFileV3.decode(restored.exportPortable(SettingsFileV2.defaults))?.preserved)
        val previous = assertNotNull(restored.previous.value)
        restored.select("other")
        assertNull(restored.previous.value)
        assertFalse(restored.undo(previous))
        restored.select("first")
        assertFalse(restored.undo(previous))
        val undo = assertNotNull(restored.previous.value)
        assertTrue(restored.undo(undo))
        assertFalse(restored.undo(undo))
        assertEquals(local, layer().values.value)
        assertTrue(layer().preserved.value.isEmpty())
    }

    @Test fun partialAppearanceCannotMixWithAnotherProfileOrOverrideLaterEdits() {
        val profile = layer()
        profile.applyPortable(assertNotNull(SettingsFileV3.decode(file(
            """["x.appearance_style","classic"],["x.appearance_surface","classic"],["x.other",1]"""))))
        profile.applyPortable(assertNotNull(SettingsFileV3.decode(file(
            """["x.appearance_style","future"],["audio.eq_enabled",false]"""))))
        val output = assertNotNull(SettingsFileV3.decode(profile.exportPortable(SettingsFileV2.defaults)))
        assertEquals(mapOf("x.appearance_style" to JsonPrimitive("future"), "x.other" to JsonPrimitive(1)), output.preserved)
        val undo = assertNotNull(profile.previous.value)
        profile.drop("audio.eq_enabled")
        assertFalse(profile.undo(undo))
        assertNull(layer().previous.value)
        for (value in listOf("1", "true", """"custom"""", """"custom:one"""")) {
            for (key in SettingsFileV3.appearance) assertNull(SettingsFileV3.decode(file("""["$key",$value]""")))
        }
    }

    @Test fun nativeLayoutAndEqStayIntactAcrossPortableAndLegacyImports() {
        val full = SettingsFileV2.defaults + mapOf(
            "look.type_grid" to true, "look.library_density" to "roomy", "player.waveform" to true,
            "audio.eq_headroom" to true, "home.sections" to "recent,resume,liked|server",
            "player.surface_material" to "glass", "player.surface_opacity" to 47,
        )
        val raw = SettingsFileV2.encode(full)
        assertEquals(full, SettingsFileV2.decode(raw))
        val preview = assertNotNull(SettingsProfile.readDocument(raw.byteInputStream()))
        val layer = layer()
        layer.replace(SettingsFileV2.parseValues(preview.values))
        val data = file("""["x.appearance_style","sonar"],["x.appearance_surface","monolith"],["x.appearance_axis","quiet"],["audio.eq_enabled",false],["audio.eq_presets",[["Ночь [L], (2) 音",[0,1,2,3,4,5,4,3,2,1,0,-1]]]]""")
        val parsed = assertNotNull(SettingsFileV3.decode(data))
        layer.applyPortable(parsed)
        val restarted = layer("first")
        assertEquals(full + parsed.applied, restarted.values.value)
        val old = assertNotNull(SettingsFileV2.decode("""["sonarprefs",2,"android",[["player.sleep_button",true]]]"""))
        restarted.replace(restarted.values.value + old)
        assertEquals(full + parsed.applied + old, layer("first").values.value)
        val output = assertNotNull(SettingsFileV3.decode(restarted.exportPortable(restarted.values.value)))
        assertEquals(parsed.preserved, output.preserved)
        assertEquals(parsed.applied["audio.eq_presets"], output.applied["audio.eq_presets"])
        assertTrue(restarted.undo(assertNotNull(restarted.previous.value)))
        assertEquals(full + parsed.applied, layer("first").values.value)
    }

    @Test fun customWallpaperStaysLocalAndIsAbsentFromInterPlatformFiles() {
        val current = mapOf("appearance.background" to "custom", "appearance.bg_dim" to 30, "audio.eq_enabled" to true)
        val profile = layer()
        profile.replace(current)
        assertEquals(current, SettingsFileV2.decode(SettingsFileV2.encode(current)))
        val portable = assertNotNull(SettingsFileV3.decode(profile.exportPortable(current)))
        assertEquals(mapOf("audio.eq_enabled" to true), portable.applied)
        assertFalse("appearance.background" in portable.preserved)
        assertEquals(current, profile.values.value)
        assertEquals(current, layer().values.value)
    }

    @Test fun nativeLayoutRejectsUnknownSectionsAndUnexpectedTypes() {
        val raw = SettingsFileV2.encode(mapOf("home.sections" to "recent|liked", "look.library_density" to "normal"))
        for (invalid in listOf("unknown|", "recent,recent|", "recent|liked,path", "recent||liked", "recent|liked,liked"))
            assertNull(SettingsFileV2.decode(raw.replace("recent|liked", invalid)))
        assertNull(SettingsFileV2.decode(raw.replace("normal", "gallery")))
        assertNull(SettingsFileV2.decode(raw.replace("recent|liked", "../private")))
    }
}
