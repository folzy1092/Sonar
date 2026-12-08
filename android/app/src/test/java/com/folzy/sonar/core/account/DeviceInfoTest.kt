package com.folzy.sonar.core.account

import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.string
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class DeviceInfoTest {
    @Test
    fun nameJoinsManufacturerAndModel() {
        assertEquals("Google Pixel 9", DeviceInfo.name("Google", "Pixel 9"))
        assertEquals("Samsung SM-S928B", DeviceInfo.name("samsung", "SM-S928B"))
    }

    @Test
    fun nameDoesNotRepeatManufacturerInModel() {
        assertEquals("OnePlus 12", DeviceInfo.name("OnePlus", "OnePlus 12"))
        assertEquals("Xiaomi 14", DeviceInfo.name("xiaomi", "Xiaomi 14"))
    }

    @Test
    fun nameFallsBackWhenSystemSaysNothing() {
        assertEquals("Android", DeviceInfo.name(null, null))
        assertEquals("Android", DeviceInfo.name(" ", ""))
        assertEquals("Google", DeviceInfo.name("google", null))
        assertEquals("Pixel 9", DeviceInfo.name(null, "Pixel 9"))
    }

    @Test
    fun emulatorGetsMark() {
        assertEquals("Google sdk_gphone64_arm64 (эмулятор)", DeviceInfo.name("Google", "sdk_gphone64_arm64", isEmulator = true))
    }

    @Test
    fun emulatorDetection() {
        assertTrue(DeviceInfo.looksLikeEmulator("google/sdk_gphone64_arm64/emu64a:15/…", "sdk_gphone64_arm64", "ranchu"))
        assertTrue(DeviceInfo.looksLikeEmulator("generic/vbox86p/vbox86p:9", "Custom Phone", "vbox86"))
        assertTrue(DeviceInfo.looksLikeEmulator(null, "Android Emulator", null))
        assertFalse(DeviceInfo.looksLikeEmulator("google/husky/husky:15/AP4A/…:user/release-keys", "Pixel 8 Pro", "husky"))
        assertFalse(DeviceInfo.looksLikeEmulator(null, null, null))
    }

    @Test
    fun osVersionReadsReleaseOrApi() {
        assertEquals("Android 15", DeviceInfo.osVersion("15", 35))
        assertEquals("Android API 35", DeviceInfo.osVersion(null, 35))
        assertEquals("Android API 35", DeviceInfo.osVersion(" ", 35))
    }

    @Test
    fun descriptorMatchesApiFields() {
        val json = DeviceInfo.descriptor("dev-1", "Google Pixel 9", "Android 15", "0.1.0", 7)

        assertEquals("dev-1", json.getValue("id").string)
        assertEquals("Google Pixel 9", json.getValue("name").string)
        assertEquals("android", json.getValue("platform").string)
        assertEquals(NowPushGate.PLATFORM, json.getValue("platform").string)
        assertEquals("Android 15", json.getValue("os").string)
        assertEquals("0.1.0", json.getValue("app_version").string)
        assertEquals(7, json.getValue("build").int)
    }

    @Test
    fun descriptorOmitsUnknownBuild() {
        val json = DeviceInfo.descriptor("dev-1", "Pixel", "Android 15", "0.0.0", null)

        assertFalse("build" in json)
    }
}
