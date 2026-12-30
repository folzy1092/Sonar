package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.providers.FallbackReason
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.SoundCloud
import com.folzy.sonar.core.providers.Unplayable
import com.folzy.sonar.core.providers.Yandex
import com.folzy.sonar.core.providers.aliasRef
import com.folzy.sonar.core.providers.fallbackMatch

// Порт `MusicCore.downloadSource` (`ios/Sonar/Core/Providers/MusicCore.swift`) — **менять в обоих местах: iOS и Android.**
// Откуда скачать трек файлом. Яндекс — mp3 / FLAC как для плеера. SoundCloud: Яндекс-двойник (если включено
// «SoundCloud в качестве Яндекса»), иначе прямой mp3 SoundCloud, иначе HLS склейкой (`HttpFileDownloader.fetchHls`),
// иначе двойник всё равно; ничего — «Этот трек нельзя скачать». YouTube Music — прямая ссылка googlevideo (AAC), файл берётся
// кусками (`HttpFileDownloader`, `GVideo`). Spotify — резерв: сам не скачивается.

/** Текст ошибки, когда файлом трек не взять (экран переводит его через `t`). */
const val CANNOT_DOWNLOAD = "Этот трек нельзя скачать"

private const val SPOTIFY_NEEDS_FALLBACK = "Spotify: нужен резервный сервис"

suspend fun MusicCore.downloadSource(ref: String): DownloadSource {
    ready()
    val (kind, id) = MusicCore.split(ref)
    return when (kind) {
        "sp" -> throw Unplayable(FallbackReason.Premium, SPOTIFY_NEEDS_FALLBACK)
        "ym" -> DownloadSource.from(withYandex { it.stream(id, Yandex.LOSSLESS_KBPS) }) ?: throw ServiceError(CANNOT_DOWNLOAD)
        "sc" -> soundCloudDownload(ref, id)
        // ссылка на googlevideo живёт недолго — берём свежую, не из кэша плеера
        "yt" -> DownloadSource.from(stream(ref, fresh = true)) ?: throw ServiceError(CANNOT_DOWNLOAD)
        else -> throw ServiceError("Неизвестный источник в $ref")
    }
}

private suspend fun MusicCore.soundCloudDownload(ref: String, id: String): DownloadSource {
    if (soundCloudViaYandex) twinDownload(ref)?.let { return it }
    progressiveDownload(ref, id)?.let { return it }
    soundCloudHls(ref)?.let { return it }
    if (!soundCloudViaYandex) twinDownload(ref)?.let { return it }
    throw ServiceError(CANNOT_DOWNLOAD)
}

/** Прямой mp3 SoundCloud, если он есть; сохранённый JSON мог протухнуть (`track_authorization`) — тогда берём трек заново. */
private suspend fun MusicCore.progressiveDownload(ref: String, id: String): DownloadSource? {
    val json = cachedRaw(ref) ?: withSoundCloud { it.trackJson(id) }.also { rememberRaw(ref, it) }
    val progressive = SoundCloud.pickProgressive(json) ?: return null
    var stream = MusicCore.attempt { withSoundCloud { it.stream(json, progressive) } }
    if (stream == null) {
        val fresh = MusicCore.attempt { withSoundCloud { it.trackJson(id) } }
        val again = fresh?.let { SoundCloud.pickProgressive(it) }
        if (fresh != null && again != null) {
            rememberRaw(ref, fresh)
            stream = MusicCore.attempt { withSoundCloud { it.stream(fresh, again) } }
        }
    }
    return stream?.let(DownloadSource::from)
}

/** Лучший HLS SoundCloud (AAC → mp3), не превью — склеить в файл. */
private suspend fun MusicCore.soundCloudHls(ref: String): DownloadSource? {
    val json = cachedRaw(ref) ?: return null
    val transcoding = SoundCloud.pickTranscoding(json) ?: return null
    if (transcoding["format"]["protocol"].string != "hls" || transcoding["snipped"].bool == true) return null
    val stream = MusicCore.attempt { withSoundCloud { it.stream(json, transcoding) } } as? StreamSource.Hls ?: return null
    val mpeg = transcoding["format"]["mime_type"].string == "audio/mpeg"
    return DownloadSource(stream.url, if (mpeg) "mp3" else "m4a", stream.quality, isHls = true)
}

/** Тот же трек на Яндексе файлом (сверка и память пар — общие с резервом). */
private suspend fun MusicCore.twinDownload(ref: String): DownloadSource? {
    val generation = currentYandexGeneration()
    if (!hasYandex) return null
    val wanted = fallbackMatch(ref, null) ?: return null
    val alias = aliasRef(ref, wanted, ServiceID.Ym, generation) ?: return null
    withYandexGeneration(generation) { }
    val stream = MusicCore.attempt { stream(alias, expectedYandexGeneration = generation) } ?: return null
    return withYandexGeneration(generation) { DownloadSource.from(stream) }
}
