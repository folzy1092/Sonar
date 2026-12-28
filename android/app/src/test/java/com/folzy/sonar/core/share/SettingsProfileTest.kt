package com.folzy.sonar.core.share

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class SettingsProfileTest {
    private val raw = "v1.android.mode=focus~discovery=low~language=en~genre=rap~pitchLinked=off"
    private val expected = mapOf("mode" to "focus", "discovery" to "low", "language" to "en", "genre" to "rap", "pitchLinked" to "off")

    @Test fun retiredAudioValuesDoNotDiscardTheOtherPreferences() {
        val raw = """["sonarprefs",2,"android",[["audio.quality","low"],["audio.blend_length",16],["audio.blend_type","filter"],["audio.crossfade",8]]]"""
        val expected = mapOf("audio.blend_type" to "filter", "audio.crossfade" to 8)
        assertEquals(expected, SettingsFileV2.decode(raw))
        assertEquals(expected, SettingsFileV2.decode(SettingsFileV2.encode(expected)))
        for (key in SettingsFileV2.retiredAudioKeys) {
            assertFalse(key in SettingsFileV2.defaults)
            assertFalse(com.folzy.sonar.core.sync.SyncPolicy.settingSyncs(key))
        }
    }

    @Test fun siteToAppFileAndPartial() {
        assertEquals(raw, SettingsProfile.encode(expected))
        assertEquals(expected, SettingsProfile.fromLink(SettingsProfile.SCHEME + raw))
        for (ending in listOf("", "\r\n","\n")) assertEquals(expected, SettingsProfile.readFile((raw + ending).byteInputStream()))
        assertEquals(mapOf("genre" to "any"), SettingsProfile.parse("v1.android.genre=any"))
        assertNull(SettingsProfile.fromLink(SettingsProfile.SITE + raw)) // native registration must not hijack website preview
    }
    @Test fun malformedForeignAndSensitiveFieldsRejectWholeProfile() {
        for (invalid in listOf("v2.android.mode=focus","v1.ios.mode=focus","v1.windows.mode=focus","v1.android.",
            "$raw~", "$raw~mode=focus", "$raw~token=on", "$raw~lyricsMode=words", "v1.android.mode=UNKNOWN",
            "v1.android.mode==focus","v1.android.mode=foc%75s", "$raw?more", "$raw#more","$raw\r","$raw\n\n",
            "$raw\u0000", "в1.android.mode=focus", raw.repeat(100))) {
            assertNull(invalid, SettingsProfile.parse(invalid))
            assertNull(invalid, SettingsProfile.readFile(invalid.byteInputStream()))
        }
        assertNull(SettingsProfile.readFile(ByteArrayInputStream(byteArrayOf(-1) + raw.toByteArray())))
    }
    @Test fun endlessStreamIsBounded() {
        var received = 0
        val endless = object : InputStream() {
            override fun read(): Int { received++; return 65 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { received += len; return len }
        }
        assertNull(SettingsProfile.readFile(endless))
        assertEquals(2051, received)
    }
    @Test fun lateFileAndReplacedConfirmationCannotApply() {
        val old = SettingsProfileInbox.begin()
        val latest = SettingsProfileInbox.begin()
        assertFalse(SettingsProfileInbox.offer(old, expected))
        assertNull(SettingsProfileInbox.preview.value)
        assertTrue(SettingsProfileInbox.offer(latest, expected))
        val shown = SettingsProfileInbox.preview.value!!
        val next = SettingsProfileInbox.begin()
        assertTrue(SettingsProfileInbox.offer(next, expected))
        assertFalse(SettingsProfileInbox.take(shown))
        val fresh = SettingsProfileInbox.preview.value!!
        assertTrue(SettingsProfileInbox.take(fresh))
        assertFalse(SettingsProfileInbox.take(fresh))
    }

    @Test fun sessionBoundaryDropsOldChooserAndRenderedButtonEvenAfterReturningToSameAccount() {
        val fileA = SettingsProfileInbox.begin()
        assertTrue(SettingsProfileInbox.offer(fileA, expected))
        val shownA = SettingsProfileInbox.preview.value!!
        SettingsProfileInbox.invalidate() // sign out of A
        val fileB = SettingsProfileInbox.begin()
        SettingsProfileInbox.invalidate() // sign in to a new session for A
        assertNull(SettingsProfileInbox.preview.value)
        assertFalse(SettingsProfileInbox.offer(fileA, expected))
        assertFalse(SettingsProfileInbox.offer(fileB, expected))
        var writes = 0
        assertFalse(SettingsProfileInbox.take(shownA) { writes++ })
        assertEquals(0, writes)
        val newA = SettingsProfileInbox.begin()
        assertTrue(SettingsProfileInbox.offer(newA, expected))
        assertTrue(SettingsProfileInbox.take(SettingsProfileInbox.preview.value!!) { writes++ })
        assertEquals(1, writes)
    }
    @Test fun accountChangeDuringDocumentOpenCancelsExport() {
        val raw = SettingsFileV2.encode(SettingsFileV2.defaults)
        val output = java.io.ByteArrayOutputStream()
        val old = SettingsProfileInbox.begin()
        assertFalse(SettingsProfileInbox.export(old, raw) {
            SettingsProfileInbox.invalidate()
            output
        })
        assertEquals(0, output.size())
        assertFalse(SettingsProfileInbox.export(old, raw) { error("Устаревший запрос не открывает документ") })
        assertTrue(SettingsProfileInbox.export(SettingsProfileInbox.begin(), raw) { output })
        assertArrayEquals(SettingsFileV2.fileBytes(raw), output.toByteArray())
    }

    @Test fun fullFileReviewApplyRestartAndManualEdit() {
        val disk = mutableMapOf<String, String>()
        fun open() = ProfileLayer(disk::get) { key, raw -> if (raw == null) disk.remove(key) else disk[key] = raw }
        val presets = com.folzy.sonar.features.player.EqualizerUserPresets.encode(
            listOf(com.folzy.sonar.playback.fx.EqMath.Preset("Бас", List(12) { 2.0 })))
        val data = SettingsFileV2.defaults + mapOf("audio.eq_presets" to presets, "player.surface_material" to "glass", "player.surface_opacity" to 37,
            "audio.eq" to "-3,2,1,-1,0,1,-1,-4,-2,3,0,0", "audio.eq_enabled" to false, "wave.discovery" to "high")
        val raw = SettingsFileV2.encode(data)
        assertTrue(raw.contains("Бас"))
        assertNull(SettingsFileV2.decode(raw.replace("Бас", "file:///name")))
        val bytes = SettingsFileV2.fileBytes(raw)
        assertEquals(raw, bytes.decodeToString())
        val file = requireNotNull(SettingsProfile.readFile(bytes.inputStream()))
        val layer = open().apply { select("first") }
        fun preview(): SettingsProfileInbox.Preview {
            assertTrue(SettingsProfileInbox.offer(SettingsProfileInbox.begin(), file))
            return requireNotNull(SettingsProfileInbox.preview.value)
        }
        assertTrue(SettingsProfileInbox.take(preview()))
        assertTrue(disk.isEmpty())
        val confirmed = preview()
        assertTrue(SettingsProfileInbox.take(confirmed) { layer.replace(SettingsFileV2.parseValues(confirmed.values)) })
        assertFalse(SettingsProfileInbox.take(confirmed))
        val restored = open().apply { select("first") }
        assertEquals(data, restored.values.value)
        assertEquals(raw, SettingsFileV2.encode(restored.values.value))
        restored.select("second")
        assertTrue(restored.values.value.isEmpty())
        restored.select("first")
        restored.drop("player.surface_opacity")
        assertEquals(data - "player.surface_opacity", restored.values.value)
        restored.replace(emptyMap())
        assertTrue(disk.isEmpty())
    }

    @Test fun punctuationInPresetNamesSurvivesFileAndCancelledPreview() {
        val presets = com.folzy.sonar.features.player.EqualizerUserPresets.encode(
            listOf("Вечер, ]", "Бас \"[, }\"").map { com.folzy.sonar.playback.fx.EqMath.Preset(it, List(12) { 2.0 }) })
        val data = mapOf("audio.eq_presets" to presets, "player.surface_opacity" to 37)
        val raw = SettingsFileV2.encode(data)
        val file = requireNotNull(SettingsProfile.readFile(raw.byteInputStream()))
        assertEquals(data, SettingsFileV2.parseValues(file))
        for (bad in listOf("file:///name", "user@site", "\\uD800", "\\u0000", "x".repeat(25))) {
            assertNull(SettingsProfile.readFile(raw.replace("Вечер, ]", bad).byteInputStream()))
        }
        assertNull(SettingsFileV2.decode("[".repeat(1000) + raw + "]".repeat(1000)))
        assertTrue(SettingsProfileInbox.offer(SettingsProfileInbox.begin(), file))
        val shown = requireNotNull(SettingsProfileInbox.preview.value)
        assertTrue(SettingsProfileInbox.take(shown))
        assertFalse(SettingsProfileInbox.take(shown) { fail("Отменённый профиль применён") })
    }

    @Test fun invalidV2RejectsAllFields() {
        val prefix = """["sonarprefs",2,"android",[["player.surface_opacity",35],"""
        for (entry in listOf("""["account","x"]""", """["player.surface_opacity",65]""",
            """["player.pitch",+2]""", """["player.pitch",01]""", """["audio.eq_enabled",TRUE]""",
            """["audio.eq",[1]]""", """["audio.eq_enabled","true"]""", """["player.pitch",13]""",
            """["player.surface_material",{}]""", """["audio.eq_enabled",1]""")) {
            assertNull(SettingsProfile.readFile((prefix + entry + "]]").byteInputStream()))
        }
        val good = SettingsFileV2.encode(SettingsFileV2.defaults)
        for (bad in listOf("\uFEFF" + good, good.replace("android", "ios"), good + " ".repeat(65536)))
            assertNull(SettingsProfile.readFile(bad.byteInputStream()))
    }
}
