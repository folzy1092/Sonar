package com.folzy.sonar.core.storage

import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.downloads.LikedAutoDownload
import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Снимок выбранных списков до подтверждения, без обращения к провайдеру. */
internal data class TravelPlaylists(
    val owner: Long,
    val source: List<SonarPlaylist>,
    val quality: String,
    val pending: List<Track>,
    val covers: Int,
    val lyrics: Int,
    val free: Long?,
) {
    val batch = DownloadPlan.Batch(pending, quality, free)

    fun accepts(now: TravelPlaylists): Boolean =
        owner == now.owner && source == now.source && quality == now.quality &&
            batch.fits && now.batch.fits && pending == now.pending && covers == now.covers && lyrics == now.lyrics

    companion object {
        suspend fun estimate(
            owner: Long,
            source: List<SonarPlaylist>,
            quality: String,
            free: Long?,
            have: (String) -> Boolean,
            hasCover: (String) -> Boolean,
            hasLyrics: (String) -> Boolean,
        ): TravelPlaylists {
            val seen = mutableSetOf<String>()
            val missingCovers = mutableSetOf<String>()
            val pending = mutableListOf<Track>()
            var missingLyrics = 0
            for (list in source) for (track in list.tracks) {
                currentCoroutineContext().ensureActive()
                val ref = track.ref
                if (!track.available || !LikedAutoDownload.canDownload(ref) ||
                    (!ref.startsWith("sc:") && !ref.startsWith("ym:")) ||
                    ref.length <= 3 || !seen.add(ref) || have(ref)
                ) continue
                pending.add(track)
                track.coverUrl?.let { url ->
                    if ((url.startsWith("https://") || url.startsWith("http://")) && !hasCover(url)) {
                        missingCovers.add(DownloadStore.coverName(url))
                    }
                }
                if (!hasLyrics(ref)) missingLyrics++
            }
            return TravelPlaylists(owner, source, quality, pending, missingCovers.size, missingLyrics, free)
        }
    }
}
