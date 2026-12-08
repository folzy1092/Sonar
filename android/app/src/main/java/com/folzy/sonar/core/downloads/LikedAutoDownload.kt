package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag

// Порт `ios/Sonar/Core/Storage/LikedAutoDownload.swift` — автоскачивание Любимых (`docs/OFFLINE.md` §8.3, как ПК `fillLiked`):
// при запуске, после лайка и когда вернулся Wi-Fi недостающие лайки встают в очередь «Скачать» — свежие первыми, пока всё
// скачанное влезает в `storage.auto_download_limit_gb`. Только по безлимитной сети, в офлайне — ничего. Не по кругу:
// трек, что уже не скачался (`DownloadStore.isFailed`), и треки, которые файлом не взять (`yt:`, `sp:`, `local:`), пропускаются;
// ошибки автоскачивания — без тоста. Ручное «Скачать» пробует снова.
// **Менять в обоих местах: iOS и Android.**

object LikedAutoDownload {
    private const val GIGABYTE: Long = 1L shl 30
    private val NOT_DOWNLOADABLE_PREFIXES = listOf("yt:", "sp:", "local:")

    /** Можно ли вообще скачать файлом (YouTube Music, Spotify и локальные — нет: автоскачивание их не трогает). */
    fun canDownload(ref: String): Boolean = NOT_DOWNLOADABLE_PREFIXES.none { ref.startsWith(it) }

    /** Что поставить в очередь: недостающие лайки по порядку, пока скачанное + стоящее в очереди + новое ≤ лимита. */
    fun plan(
        liked: List<Track>,
        isDownloaded: (String) -> Boolean,
        isQueued: (String) -> Boolean,
        downloadedBytes: Long,
        limitGB: Int,
        quality: String,
        isFailed: (String) -> Boolean = { false },
    ): List<Track> {
        val queued = liked.filter { isQueued(it.ref) }
        val missing = liked.filter {
            canDownload(it.ref) && !isDownloaded(it.ref) && !isQueued(it.ref) && !isFailed(it.ref)
        }
        val used = downloadedBytes + DownloadPlan.batchBytes(queued, quality)
        return DownloadPlan.fitToLimit(missing, used, limitGB.toLong() * GIGABYTE, quality)
    }

    /** Чего из Любимых нет на телефоне — для подтверждения при включении. */
    fun missing(liked: List<Track>, store: DownloadStore): List<Track> =
        liked.filter { canDownload(it.ref) && !store.isDownloaded(it.ref) && !store.isQueued(it.ref) && !store.isFailed(it.ref) }

    fun limitGB(settings: DownloadSettings): Int = maxOf(1, settings.limitGB)

    /** Докачать Любимые в пределах лимита. Тихо: без сообщений, выключено / офлайн / не безлимитная сеть — ничего. */
    fun fill(
        liked: List<Track>,
        store: DownloadStore,
        settings: DownloadSettings,
        isUnmetered: Boolean,
        isOffline: Boolean = OfflineFlag.isOn,
    ) {
        if (!settings.autoDownloadLiked || isOffline || !isUnmetered) return
        val tracks = plan(
            liked = liked,
            isDownloaded = store::isDownloaded,
            isQueued = store::isQueued,
            downloadedBytes = store.totalBytes,
            limitGB = limitGB(settings),
            quality = settings.quality,
            isFailed = store::isFailed,
        )
        store.download(tracks, silent = true)
    }
}
