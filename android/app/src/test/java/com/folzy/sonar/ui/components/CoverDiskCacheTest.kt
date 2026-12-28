package com.folzy.sonar.ui.components

import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.*
import okio.Path.Companion.toOkioPath
import org.junit.Test

class CoverDiskCacheTest {
    @Test fun settingsFollowThePhoneLimits() {
        assertEquals(listOf(128, 256, 512, 1024), CoverLimits.choices)
        for (value in listOf(null, -5, 0, 4096)) assertEquals(256, CoverLimits.checked(value))
        assertEquals(1_073_741_824L, CoverLimits.bytes(1024))
    }

    @Test fun lowerLimitEvictsLeastRecentlyUsedAndKeepsOtherMedia() = runBlocking {
        val root = Files.createTempDirectory("image-limits").toFile()
        val dir = root.resolve("images").toOkioPath()
        val track = root.resolve("offline.jpg").apply { writeText("offline") }
        val cache = CoverDiskCache(dir, 4096)
        try {
            for (key in listOf("first", "second", "third")) {
                val editor = assertNotNull(cache.openEditor(key))
                editor.data.toFile().writeBytes(ByteArray(900))
                editor.commit()
            }
            cache.openSnapshot("first")!!.close()
            assertEquals(2700L, cache.size)
            cache.resize(2000)
            assertTrue(cache.size <= 2000L)
            assertNull(cache.openSnapshot("second"))
            cache.openSnapshot("first")!!.close()
            cache.resize(8192)
            assertEquals(8192L, cache.maxSize)
            cache.shutdown()
            val reopened = CoverDiskCache(dir, 8192)
            try {
                assertEquals(1800L, reopened.size)
                reopened.clear()
                assertEquals(0L, reopened.size)
                assertEquals("offline", track.readText())
            } finally { reopened.shutdown() }
        } finally {
            cache.shutdown()
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun resizingWaitsForReadersAndWritersThroughHandOffs() = runBlocking {
        val dir = Files.createTempDirectory("image-edit").toFile()
        val cache = CoverDiskCache(dir.toOkioPath(), 4096)
        try {
            val writer = assertNotNull(cache.openEditor("cover"))
            writer.data.toFile().writeText("image")
            val resizing = async(start = CoroutineStart.UNDISPATCHED) { cache.resize(900) }
            assertFalse(resizing.isCompleted)
            val reader = assertNotNull(writer.commitAndOpenSnapshot())
            assertEquals("image", reader.data.toFile().readText())
            val next = assertNotNull(reader.closeAndOpenEditor())
            reader.close()
            yield()
            assertFalse(resizing.isCompleted)
            next.abort()
            withTimeout(5000) { resizing.await() }
            assertEquals(900L, cache.maxSize)
            cache.openSnapshot("cover")!!.close()
        } finally {
            cache.shutdown()
            dir.deleteRecursively()
        }
        Unit
    }
}
