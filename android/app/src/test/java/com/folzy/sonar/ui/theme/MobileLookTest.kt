package com.folzy.sonar.ui.theme

import org.junit.Assert.*
import org.junit.Test

class MobileLookTest {
    @Test fun defaultMatchesIOSCapsuleWithoutDestroyingExplicitAndroidProgress() {
        assertEquals(MobileLook.presets.getValue("capsule"), MobileLook.mini(emptyMap()))
        assertEquals("none", MobileLook.mini(mapOf("android.mini.line" to false)).progress)
        assertEquals("line", MobileLook.mini(mapOf("android.mini.line" to true)).progress)
        assertEquals("fill,ring", MobileLook.mini(mapOf("android.mini.line" to false, MobileLook.PROGRESS to "fill,ring")).progress)
    }
    @Test fun oldImportedOverrideWinsOverUnrelatedNewerDiskSettings() {
        val disk = mapOf(MobileLook.PROGRESS to "ring", MobileLook.SHAPE to "rounded")
        val merged = MobileLook.mini(MobileLook.overlay(disk,mapOf("android.mini.line" to false)))
        assertEquals("none",merged.progress); assertEquals("rounded",merged.shape)
        assertEquals("ring",MobileLook.mini(MobileLook.overlay(disk,emptyMap())).progress)
    }
    @Test fun presetComponentsRoundTripWithoutStalePresetNames() {
        assertEquals(4,MobileLook.presets.size)
        MobileLook.presets.forEach { (_, mini) ->
            assertEquals(mini,MobileLook.mini(mini.fields()))
            mini.fields().forEach { (key,value) -> assertEquals(value, MobileLook.allowed(key, value)) }
        }
        assertFalse(MobileLook.presets.containsValue(MobileLook.presets.getValue("deck").copy(shape="circle")))
    }
    @Test fun progressCombinationsCanonicalAcrossOrderAndRoundTrip() {
        for (start in MobileLook.choices.getValue(MobileLook.PROGRESS).split(' ')) for (flag in MobileLook.flags) {
            val next = MobileLook.toggle(start,flag)
            assertEquals(next, MobileLook.allowed(MobileLook.PROGRESS,next))
            assertEquals(start,MobileLook.toggle(next,flag))
            assertNotEquals(start,next)
        }
    }
    @Test fun fourTabStylesShareHitAreasAndAdaptToNarrowWindow() {
        assertEquals(360f,MobileLook.width("standard",360f,16f,4),0f)
        assertEquals(360f,MobileLook.width("rounded",360f,16f,4),0f)
        assertEquals(328f,MobileLook.width("floating",360f,16f,4),0f)
        assertEquals(244f,MobileLook.width("compact",360f,16f,4),0f)
        assertEquals(128f,MobileLook.width("compact",160f,16f,4),0f)
        assertEquals(0f,MobileLook.width("compact",24f,16f,4),0f)
    }
    @Test fun badPersistedEnumsFallBackAndNoArbitraryDataIsPortable() {
        assertEquals("dark",MobileLook.allowed(MobileLook.MODE,"token"))
        assertEquals("floating",MobileLook.allowed(MobileLook.TAB,"https://outside"))
        assertEquals(4f,MobileLook.radius("none",52f),0f)
        assertEquals(26f,MobileLook.radius("pill",52f),0f)
        assertEquals(6f,MobileLook.radius("rounded",12f),0f)
        assertTrue(MobileLook.choices.keys.none { "path" in it || "uri" in it || "token" in it })
    }
}
