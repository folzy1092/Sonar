package com.folzy.sonar.core.storage

import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Test

class TrackCacheTest {
    private class Fixture(val dir: File) {
        var now = 1_800_000_000_000L
        var enabled = true
        var owner = "one"
        var limit = 1024L
        var playing = emptySet<String>()
        var excluded = emptySet<String>()
        val bytes = "ID3_synthetic".toByteArray()
        val length = bytes.size.toLong()
        val headers = mapOf("Cache-Control" to listOf("public, max-age=60"), "Content-Length" to listOf("$length"),
            "Content-Type" to listOf("audio/mpeg"))
        fun track(ref: String) = Track(ref, "Title", "Artist", durationMs = 10000, url = "private-link")
        fun fresh() = TrackCache(File(dir, "cache"), CoroutineScope(Dispatchers.Unconfined),
            { owner }, { enabled }, { limit }, { it in excluded }, { playing }, { now }, Dispatchers.Unconfined)
            .apply { load() }
        val cache = fresh()
        fun receive(ref: String, data: ByteArray = bytes, mime: String = "audio/mpeg"): String {
            val key = assertNotNull(cache.register(track(ref)))
            val capture = assertNotNull(cache.open(key, length, headers + ("Content-Type" to listOf(mime))))
            capture.write(data, 0, data.size)
            capture.close()
            return key
        }
        fun heard(ref: String) = cache.heard(receive(ref), ref, 9000)
    }

    private fun withCache(test: Fixture.() -> Unit) {
        val dir = Files.createTempDirectory("track-cache-test").toFile()
        try { Fixture(dir).test() } finally { dir.deleteRecursively() }
    }

    @Test fun explicitPermissionAndWholeProgressiveFileRequired() = withCache {
        fun expires(key: String, value: String) = TrackCachePolicy.expires(headers + (key to listOf(value)), length, now)
        for (rule in listOf("", "public", "max-age=60", "public, max-age=0", "private, max-age=3600",
                "public, max-age=60, no-store", "public, max-age=60, no-cache", "public, max-age=60, must-revalidate"))
            assertNull(expires("Cache-Control", rule))
        assertNull(expires("Age", "60"))
        assertNull(expires("Date", "Wed, 21 Oct 2015 07:28:00 GMT"))
        assertNull(expires("Date", "invalid"))
        assertNull(expires("Vary", "Authorization"))
        assertNull(expires("cache-control", "no-store"))
        assertNull(expires("Content-Type", "application/vnd.apple.mpegurl"))
        assertNull(expires("Content-Encoding", "gzip"))
        assertNull(expires("Content-Length", "1"))
        assertNull(expires("Content-Range", "bytes 0-12/25"))
        assertEquals(now + 60000L, expires("Content-Range", "bytes 0-${length-1}/$length"))
        assertEquals(now + 3000L, expires("Age", "57"))
        assertNull(TrackCachePolicy.expires(emptyMap(), length, now))
    }

    @Test fun listeningAndCompleteBytesAreIndependentRequirements() = withCache {
        val key = receive("sc:1")
        assertFalse(cache.has("sc:1"))
        cache.heard(key, "sc:1", 8999)
        cache.heard(receive("sc:2", bytes.copyOf(4)), "sc:2", 10000)
        cache.heard(receive("sc:3", ByteArray(bytes.size)), "sc:3", 10000)
        cache.heard(receive("sc:4", mime = "audio/flac"), "sc:4", 10000)
        cache.heard(receive("sc:5"), "sc:6", 10000)
        assertTrue(cache.tracks().isEmpty())
        heard("sc:7")
        cache.heard(receive("ym:8", "fLaC_syntheti".toByteArray(), "audio/flac"), "ym:8", 9000)
        assertEquals(2L * length, cache.totalBytes)
        assertContentEquals(bytes, cache.file("sc:7")!!.readBytes())
        assertEquals("flac", cache.file("ym:8")!!.extension)
        val restored = fresh()
        assertTrue(restored.has("sc:7"))
        assertNull(restored.tracks().first().url)
        now += 60000
        assertFalse(restored.has("sc:7"))
        assertNull(restored.file("ym:8"))
        assertEquals(0L, restored.totalBytes)
    }

    @Test fun unsupportedSourcesAndDisabledPolicyNeverPersist() = withCache {
        for (ref in listOf("sp:1", "yt:1", "local:1", "unknown:1", "sc:"))
            assertNull(cache.register(track(ref)))
        assertNull(cache.register(track("ym:1").copy(available = false)))
        excluded = setOf("sc:1")
        assertNull(cache.register(track("sc:1")))
        heard("sc:2")
        val key = receive("sc:3")
        enabled = false
        cache.maintain()
        cache.heard(key, "sc:3", 10000)
        assertFalse(cache.has("sc:3"))
        assertTrue(cache.has("sc:2"))
        assertNull(cache.register(track("sc:4")))
        excluded = setOf("sc:2")
        cache.maintain()
        assertFalse(cache.has("sc:2"))
    }

    @Test fun clearProtectsPlayingAndDownloadsAndRejectsChangedOwnerOrSnapshot() = withCache {
        val manual = File(dir, "downloads").apply { writeText("keep") }
        heard("sc:1")
        heard("sc:2")
        val stale = cache.snapshot()
        playing = setOf("sc:2")
        assertNull(cache.clear(stale))
        assertEquals(length, cache.clear(cache.snapshot()))
        assertTrue(cache.has("sc:2"))
        val oldOwner = cache.snapshot()
        val key = receive("sc:3")
        owner = "two"
        assertFalse(cache.has("sc:2"))
        assertNull(cache.clear(oldOwner))
        cache.maintain()
        cache.heard(key, "sc:3", 10000)
        assertEquals(0L, cache.totalBytes)
        assertTrue(File(dir, "cache").listFiles()!!.isEmpty())
        assertEquals("keep", manual.readText())
    }

    @Test fun limitUsesLastPlaybackTimeAndProtectsActiveFiles() = withCache {
        heard("sc:1")
        now += 5000
        heard("sc:2")
        now += 5000
        heard("sc:3")
        now += 5000
        cache.file("sc:1", touch = true)
        playing = setOf("sc:3")
        limit = 2 * length
        cache.maintain()
        assertTrue(cache.has("sc:1"))
        assertTrue(cache.has("sc:3"))
        assertFalse(cache.has("sc:2"))
        assertEquals(2 * length, cache.totalBytes)
        assertEquals(2048L shl 20, TrackCachePolicy.bytes(-1))
        assertEquals(10240L shl 20, TrackCachePolicy.bytes(10240))
    }

    @Test fun disablingDuringReadAndChangingAccountInvalidateUnfinishedData() = withCache {
        val key = assertNotNull(cache.register(track("sc:1")))
        val writing = assertNotNull(cache.open(key, length, headers))
        writing.write(bytes, 0, 4)
        enabled = false
        writing.write(bytes, 4, bytes.size - 4)
        enabled = true
        cache.heard(key, "sc:1", 10000)
        val next = receive("ym:2")
        owner = "two"
        cache.heard(next, "ym:2", 10000)
        assertTrue(cache.tracks().isEmpty())
        assertTrue(File(dir, "cache").listFiles()!!.isEmpty())
    }

    @Test fun abandonedPreloadsAndUnfinishedFilesAreBounded() = withCache {
        repeat(8) { receive("sc:$it") }
        val directory = File(dir, "cache")
        assertEquals(4, directory.listFiles()!!.count { it.extension == "part" })
        assertTrue(fresh().tracks().isEmpty())
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}
