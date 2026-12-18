package com.folzy.sonar.features.home

import androidx.compose.runtime.*
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.onboarding.StarterArtist
import com.folzy.sonar.playback.wave.StarterWavePool
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

internal data class StarterShelf(val artist: StarterArtist, val tracks: List<Track>)

/** Shares the existing mixes row. Never insert into history or the device-wide home cache. */
@Composable internal fun rememberStarterShelves(): List<StarterShelf> {
    val scoped by SonarApp.starterArtists.state.collectAsState()
    val account by SonarApp.account.state.collectAsState()
    val uid = (account as? AccountState.SignedIn)?.user?.id
    val source = scoped?.takeIf { uid != null && it.uid == uid && it.decision.status == "selected" }?.decision?.artists.orEmpty()
    val offline by OfflineFlag.state.collectAsState()
    val recent by SonarApp.history.recent.collectAsState()
    val liked by SonarApp.library.liked.collectAsState()
    val disliked by SonarApp.library.disliked.collectAsState()
    val manual by SonarApp.artistPrefs.prefs.collectAsState()
    val early = remember(uid, recent) { SonarApp.history.allPlayedRefs().size < 20 }
    if (offline || source.isEmpty() || !early) return emptyList()
    val never = remember(manual) { ArtistPrefs.split(manual).never }
    var shelves by remember(uid, source, disliked, never) { mutableStateOf(emptyList<StarterShelf>()) }
    LaunchedEffect(uid, source, liked, disliked, never) {
        val music = SonarApp.music
        shelves = coroutineScope {
            source.filter { it.name.trim().lowercase() !in never }.map { artist -> async {
                StarterShelf(artist, StarterWavePool.fromArtist(artist.ref, liked, disliked, never, music::artistTop, music::similar))
            } }.awaitAll().filter { it.tracks.isNotEmpty() }
        }
    }
    return shelves
}
