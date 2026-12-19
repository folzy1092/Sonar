package com.folzy.sonar.core.share

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class SettingsProfileTest {
    private val raw = "v1.android.mode=focus~discovery=low~language=en~genre=rap~pitchLinked=off"
    private val expected = mapOf("mode" to "focus", "discovery" to "low", "language" to "en", "genre" to "rap", "pitchLinked" to "off")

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
}
