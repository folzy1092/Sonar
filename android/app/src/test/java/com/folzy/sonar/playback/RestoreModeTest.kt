package com.folzy.sonar.playback

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import org.junit.Test

// Запись и чтение режима восстановления `general.restore` (переключатель «Плеер» → «При запуске»).
class RestoreModeTest {
    private fun memoryPreferences(initial: Map<String, String> = emptyMap()): SharedPreferences {
        val contents = initial.toMutableMap()
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putString" -> proxy.also { contents[args[0] as String] = args[1] as String }
                "apply", "commit" -> true
                else -> error("Unexpected editor method ${method.name}")
            }
        }
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> contents[args[0] as String] ?: args[1]
                "edit" -> editor
                else -> error("Unexpected preferences method ${method.name}")
            }
        } as SharedPreferences
    }

    @Test
    fun defaultsToQueueWhenNothingStored() {
        assertEquals(RestoreMode.QUEUE, RestoreMode.read(memoryPreferences()))
    }

    @Test
    fun writtenModeIsReadBack() {
        for (mode in RestoreMode.entries) {
            val prefs = memoryPreferences()
            RestoreMode.write(prefs, mode)
            assertEquals(mode, RestoreMode.read(prefs))
        }
    }

    @Test
    fun writesUnderSharedKeyAsRawString() {
        val prefs = memoryPreferences()
        RestoreMode.write(prefs, RestoreMode.TRACK)
        assertEquals("track", prefs.getString("general.restore", null))
    }

    @Test
    fun garbageFallsBackToDefault() {
        assertEquals(RestoreMode.QUEUE, RestoreMode.read(memoryPreferences(mapOf("general.restore" to "???"))))
    }

    @Test
    fun serviceIsRaisedAtLaunchOnlyWhenThereIsSomethingToRestore() {
        assertEquals(true, RestoreLaunch.needsService(RestoreMode.QUEUE, hasSnapshot = true))
        assertEquals(true, RestoreLaunch.needsService(RestoreMode.TRACK, hasSnapshot = true))
        assertEquals(false, RestoreLaunch.needsService(RestoreMode.NONE, hasSnapshot = true))
        assertEquals(false, RestoreLaunch.needsService(RestoreMode.QUEUE, hasSnapshot = false))
    }
}
