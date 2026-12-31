package com.folzy.sonar.features.search

import androidx.compose.runtime.*
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.settings.mobileFlag
import kotlinx.coroutines.CancellationException

/** Отбор с индексами исходных вхождений. Повтор одного ref не подменяет выбранную строку. */
internal data class SearchMatching(val displayed: SearchState, val original: List<Int>) {
    companion object {
        fun from(state: SearchState, censorYandex: Boolean = false, facts: (Track) -> SearchFacts): SearchMatching {
            val tracks = state.tracks
            val censor = censorYandex && !state.offline && !state.versionLookup
            if (!state.filters.active && !censor) return SearchMatching(state, tracks.indices.toList())
            val indices = tracks.indices.filter {
                val track = tracks[it]
                (!censor || !track.ref.startsWith("ym:") || !track.explicit) &&
                    (!state.filters.active || state.filters.accepts(track, facts(track)))
            }
            return SearchMatching(state.copy(tracks = indices.map(tracks::get)), indices)
        }
    }
}

@Composable
internal fun rememberSearchMatching(state: SearchState): SearchMatching {
    val filters = state.filters
    val censorYandex = mobileFlag("service.yandex.censor_tracks", false)
    val downloaded = if (filters.downloaded || filters.year != null) SonarApp.downloads.downloaded.collectAsState().value else emptyList()
    val tick = if (filters.needsAnalysis) SonarApp.blend.tick.collectAsState().value else 0
    var reading by remember(state.tracks, filters.needsAnalysis) {
        mutableStateOf(filters.needsAnalysis && state.tracks.isNotEmpty())
    }
    LaunchedEffect(state.tracks, filters.needsAnalysis) {
        if (!reading) return@LaunchedEffect
        try {
            SonarApp.blend.readForSearch(state.tracks.map { it.ref }.distinct())
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Недоступный кэш не даёт права подставить 0 вместо темпа или тональности.
        }
        reading = false
    }
    return remember(state, downloaded, tick, reading, censorYandex) {
        if (reading) return@remember SearchMatching(state.copy(loading = true, tracks = emptyList()), emptyList())
        val years = if (filters.year == null) emptyMap() else buildMap {
            for (album in state.more.albums) album.year?.let { put(album.ref, it) }
            for (track in downloaded) track.releaseYear?.let { put(track.ref, it) }
        }
        SearchMatching.from(state, censorYandex) { track ->
            val a = if (filters.needsAnalysis) SonarApp.blend.peek(track.ref) else null
            SearchFacts(filters.downloaded && SonarApp.offline.isAvailable(track.ref),
                years[track.ref] ?: track.album?.ref?.let(years::get), a?.bpm, a?.key, a != null)
        }
    }
}
