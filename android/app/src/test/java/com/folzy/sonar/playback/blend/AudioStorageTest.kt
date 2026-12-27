package com.folzy.sonar.playback.blend

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import kotlin.test.*

class AudioStorageTest {
    private val root = Files.createTempDirectory("audio-map").toFile()
    private val saved = root.resolve("saved").apply { mkdir() }
    private val wave = root.resolve("wave").apply { mkdir() }
    private val blend = root.resolve("blend").apply { mkdir() }
    private val locked = mutableSetOf("sc:1", "sc:2")
    private val map = AudioStorage(saved, wave, blend, { locked }) { file ->
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) null else {
            val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino,nlink")
            fun number(key: String) = (attrs.getValue(key) as Number).toLong()
            AudioStorage.Node(number("dev"), number("ino"), number("nlink"), file.length(), file.lastModified())
        }
    }

    private fun piece(n: Int) = blend.resolve(BlendAnalysisFiles.stem("sc:" + n) + ".mp3").apply { writeBytes(ByteArray(n)) }

    @After fun finish() { root.deleteRecursively() }

    @Test fun countsOnceSkipsLinksAndActiveReaders() = runBlocking {
        val original = saved.resolve("song.m4a").apply { writeBytes(ByteArray(100)) }
        Files.createLink(wave.resolve("copy.m4a").toPath(), original.toPath())
        Files.createLink(blend.resolve("alias.m4a").toPath(), original.toPath())
        Files.createSymbolicLink(blend.resolve("link.mp3").toPath(), original.toPath())
        wave.resolve("wave.mp3").writeBytes(ByteArray(20))
        val parts = (1..5).map(::piece)
        Files.createLink(root.resolve("other.mp3").toPath(), parts.last().toPath())
        blend.resolve("running.part").writeBytes(ByteArray(200))
        StitchReaders.reading("sc:3") {
            StitchReaders.reading("sc:3") { assertEquals(4L, map.snapshot().available) }
            val preview = map.snapshot()
            assertEquals(listOf(100L, 20L, 15L, 135L, 4L), with(preview) {
                listOf(downloadedBytes, waveBytes, blendBytes, bytes, available)
            })
            assertEquals(4L, map.clear(preview) { true })
            assertEquals(131L, map.snapshot().bytes)
            assertEquals(listOf(true, true, true, false, true), parts.map { it.exists() })
        }
        assertEquals(3L, map.snapshot().available)
        assertTrue(original.exists())
    }

    @Test fun confirmationIsInvalidAfterQueueChangesOrReplacement() = runBlocking {
        val target = piece(6)
        val first = map.snapshot()
        locked += "sc:6"
        assertNull(map.clear(first) { true })
        locked -= "sc:6"
        assertNull(map.clear(first) { false })
        StitchReaders.reading("sc:6") { assertNull(map.clear(first) { true }) }
        val replacement = root.resolve("fresh.mp3").apply { writeBytes(ByteArray(6)) }
        assertTrue(replacement.renameTo(target))
        assertNull(map.clear(first) { true })
        assertTrue(target.isFile)
        assertEquals(6L, map.clear(map.snapshot()) { true })
    }
}
