package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor

/** Общее для тестов истории: трек как `makeTrack` в `ios/SonarTests/TestSupport.swift`, запись без потоков. */
internal val directWriter = Executor { it.run() }

internal const val DAY_MS = 86_400_000L

internal fun makeTrack(ref: String, artist: String, durationMs: Int = 200_000, avatar: String? = null): Track {
    val prefix = if (ref.startsWith("ym")) "yma" else "sca"
    return Track(
        ref = ref,
        title = "Song $ref",
        artist = artist,
        artists = listOf(ArtistRef("$prefix:${artist.lowercase()}", artist, avatar)),
        durationMs = durationMs,
    )
}

internal fun tempDir(): File = Files.createTempDirectory("history-test").toFile()
