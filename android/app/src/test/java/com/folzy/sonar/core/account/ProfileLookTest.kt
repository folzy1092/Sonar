package com.folzy.sonar.core.account

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileLookTest {
    @Test
    fun colorsMatchDesktopPalette() {
        assertEquals(0xFFFF5A5FL, ProfileLook.argb("red"))
        assertEquals(0xFF4C8DFFL, ProfileLook.argb("blue"))
        assertEquals(0xFFF4F4F5L, ProfileLook.argb("white"))
        assertNull(ProfileLook.argb(""))
        assertNull(ProfileLook.argb("nope"))
        assertNull(ProfileLook.argb(null))
    }

    @Test
    fun imageBytesComeFromDataUrl() {
        assertArrayEquals(byteArrayOf(1, 2, 3), ProfileLook.imageBytes("data:image/webp;base64,AQID"))
        assertNull(ProfileLook.imageBytes(""))
        assertNull(ProfileLook.imageBytes("https://example.com/a.png"))
        assertNull(ProfileLook.imageBytes("data:image/png,AQID"))
    }
}
