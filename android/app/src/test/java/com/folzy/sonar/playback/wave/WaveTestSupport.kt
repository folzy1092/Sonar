package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track

/** Трек как `makeTrack` в `ios/SonarTests/TestSupport.swift`. */
internal fun makeTrack(
    ref: String,
    artist: String,
    title: String? = null,
    plays: Int? = null,
    tags: String? = null,
    available: Boolean = true,
    artistRef: String? = null,
): Track {
    val prefix = if (ref.startsWith("ym")) "yma" else "sca"
    return Track(
        ref = ref,
        title = title ?: "Song $ref",
        artist = artist,
        artists = listOf(ArtistRef(artistRef ?: "$prefix:${artist.lowercase()}", artist, null)),
        durationMs = 200_000,
        available = available,
        plays = plays,
        tags = tags,
    )
}

internal val zero: () -> Double = { 0.0 }

internal fun candidates(artists: List<String>, prefix: String = "sc:c", plays: Int? = 5000): List<Track> =
    artists.mapIndexed { i, artist -> makeTrack("$prefix$i", artist, plays = plays) }
