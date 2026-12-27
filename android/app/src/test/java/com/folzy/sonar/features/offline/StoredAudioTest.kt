package com.folzy.sonar.features.offline

import java.nio.file.Files
import org.junit.Test
import kotlin.test.assertEquals

class StoredAudioTest {
    @Test
    fun statusFollowsFilesEvenIfTheIndexSurvived() {
        val root = Files.createTempDirectory("stored-audio").toFile()
        try {
            val saved = root.resolve("saved")
            val cache = root.resolve("cache")
            val blend = root.resolve("blend")
            fun read() = StoredAudio.status(saved, { cache }) { blend }
            assertEquals(StoredAudio.Online, read())
            saved.createNewFile()
            cache.mkdir()
            blend.writeText("b")
            assertEquals(StoredAudio.Prepared, read())
            cache.delete()
            cache.writeText("c")
            assertEquals(StoredAudio.Temporary, read())
            saved.writeText("s")
            assertEquals(StoredAudio.Downloaded, StoredAudio.status(saved, { error("cache") }) { error("blend") })
            saved.delete()
            assertEquals(StoredAudio.Temporary, read())
            val part = root.resolve("stale.part.seg").apply { writeText("s") }
            assertEquals(StoredAudio.Online, StoredAudio.status(part, { null }) { null })
        } finally {
            root.deleteRecursively()
        }
    }
}
