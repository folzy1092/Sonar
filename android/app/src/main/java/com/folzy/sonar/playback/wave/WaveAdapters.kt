package com.folzy.sonar.playback.wave

import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.library.ArtistPrefsSplit
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore

// Настоящие источники волны: сервисы — `MusicCore`, медиатека и история — синглтоны `SonarApp`. Чистой логики здесь нет.

/** `MusicCore` как источник волны. */
class SonarWaveSource(private val core: () -> MusicCore = { SonarApp.music }) : WaveSource {
    override suspend fun similar(ref: String, limit: Int): List<Track> = core().similar(ref, limit)

    override suspend fun artistTop(ref: String, limit: Int): List<Track> = core().artistTop(ref, limit)

    override suspend fun freshReleases(artists: List<String>): List<DatedTrack> = core().freshReleases(artists)
}

/** Медиатека, история, «Вкус» и подписки приложения как вход волны. */
class SonarWaveInputs : WaveInputs {
    override fun starterArtists() = SonarApp.starterArtists.selected().map { it.ref to it.name }

    override fun discovery(): String = SonarApp.waveMixOptions.choices.value.discovery

    override fun catalog() = WaveSources.state.value

    override fun optionRevision(): Long = SonarApp.waveMixOptions.revision()

    override fun ownerId(): String? = SonarApp.account.user?.id

    override fun style(): WaveStyle.Policy = SonarApp.waveMixOptions.choices.value.let { WaveStyle.Policy(it.language, it.genre) }

    override suspend fun waveOriginals(refs: Set<String>): Map<String, List<String>> = SonarApp.lyrics.waveOriginals(refs)

    override fun liked(): List<Track> = SonarApp.library.liked.value

    override fun disliked(): Set<String> = SonarApp.library.disliked.value

    override fun moods(): Map<String, List<String>> = SonarApp.library.moods.value

    override fun recent(): List<Track> = SonarApp.history.recommendationRecent()

    override fun finishedRefs(limit: Int): List<String> = SonarApp.history.finishedRefs(limit)

    override fun allPlayedRefs(): Set<String> = SonarApp.history.allPlayedRefs()

    override fun playedRefs(withinDays: Double): Set<String> = SonarApp.history.playedRefs(withinDays)

    override fun taste(liked: List<Track>): Taste = SonarApp.history.taste(liked)

    override fun artistPrefs(): ArtistPrefsSplit = ArtistPrefs.split(SonarApp.artistPrefs.prefs.value)

    override fun followedArtists(): List<String> = SonarApp.playlists.artists.value.map { it.artist.ref }
}
