package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.home.ReleaseMath
import com.folzy.sonar.core.home.RELEASE_ARTIST_LIMIT
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.providers.MusicCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

// Android — playback/wave/WaveFresh.kt, менять в обоих местах: порт `ios/Sonar/Core/Providers/MusicCore+Releases.swift`
// `freshReleases` и `commands.rs` `fresh_candidates` (ПК). «Свежее» Sonar Mix: сырьё — свежие заливы SoundCloud и треки
// последних альбомов; отбор по дате и прослушиваниям — `WaveMath.freshPool`.

private const val SOUNDCLOUD_ARTIST_PREFIX = "sca:"
private const val SOUNDCLOUD_TRACKS_PER_ARTIST = 6
private const val ALBUMS_PER_ARTIST = 3
private const val TRACKS_PER_ALBUM = 12

/** По артисту до двух запросов; разом не больше стольких — у сервисов лимиты (как на Главной). */
private const val FRESH_PARALLEL = 6

/**
 * «Свежее» Sonar Mix: свежие заливы SoundCloud (по 6) и треки альбомов и синглов не старше 30 дней (по 3 последних альбома,
 * до 12 треков). Без Яндекса — только исполнители SoundCloud, как на ПК. Ошибка одного исполнителя остальных не роняет.
 */
suspend fun MusicCore.freshReleases(artists: List<String>, nowMs: Long = System.currentTimeMillis()): List<DatedTrack> {
    val withYandex = hasYandex
    val refs = artists.filter { withYandex || it.startsWith(SOUNDCLOUD_ARTIST_PREFIX) }.take(RELEASE_ARTIST_LIMIT)
    val today = WaveMath.today(nowMs)
    val lists = mapLimited(refs, FRESH_PARALLEL) { ref -> freshTracks(ref, today) }
    return lists.filterNotNull().flatten()
}

private suspend fun MusicCore.freshTracks(ref: String, today: Int): List<DatedTrack> {
    val out = mutableListOf<DatedTrack>()
    if (ref.startsWith(SOUNDCLOUD_ARTIST_PREFIX)) {
        val id = ref.removePrefix(SOUNDCLOUD_ARTIST_PREFIX)
        val raw = MusicCore.attempt { withSoundCloud { it.userTracks(id, SOUNDCLOUD_TRACKS_PER_ARTIST) } }.orEmpty()
        val dates = HashMap<String, String>()
        for (json in raw) {
            val trackId = json["id"].long ?: continue
            val date = ReleaseMath.soundCloudDate(json) ?: continue
            dates.putIfAbsent("sc:$trackId", date)
        }
        out += keep(raw).map { DatedTrack(it, dates[it.ref]) }
    }
    val albums = MusicCore.attempt { artistAlbums(ref) }.orEmpty()
    for (head in albums.take(ALBUMS_PER_ARTIST)) {
        if (!WaveMath.isFresh(head.released, today)) continue
        val page = MusicCore.attempt { album(head.ref) } ?: continue
        out += page.tracks.take(TRACKS_PER_ALBUM).map { DatedTrack(it, head.released) }
    }
    return out
}

/** Запросы по списку, не больше [limit] разом; упавший запрос — `null`, порядок результатов — как у [items]. */
internal suspend fun <T, R : Any> mapLimited(items: List<T>, limit: Int, call: suspend (T) -> R): List<R?> = coroutineScope {
    val gate = Semaphore(maxOf(1, limit))
    items.map { item ->
        async {
            gate.withPermit {
                try {
                    call(item)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }
    }.awaitAll()
}
