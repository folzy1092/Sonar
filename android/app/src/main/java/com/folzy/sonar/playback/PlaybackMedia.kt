package com.folzy.sonar.playback

import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ServiceErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

// Мелочи `PlaybackService`, вынесенные ради размера файла: элемент ExoPlayer, подгрузка следующего трека, текст сбоя.

private const val TAG = "SonarPlayback"

/**
 * Элемент ExoPlayer для [track] с готовым потоком [source]: ref — в `mediaId`, название и обложка — в метаданных.
 * [localCover] — обложка с телефона (скачанное, кэш волны): без неё в офлайне уведомление осталось бы без картинки.
 */
internal fun mediaItemOf(track: Track, source: StreamSource, localCover: Uri? = null): MediaItem {
    val metadata = MediaMetadata.Builder()
        .setTitle(track.title)
        .setArtist(track.artist)
        .setArtworkUri(localCover ?: track.coverUrl?.let(Uri::parse))
        .setDurationMs(track.durationMs.takeIf { it > 0 }?.toLong())
        .build()
    val builder = MediaItem.Builder().setMediaId(track.ref).setUri(source.url).setMediaMetadata(metadata)
    if (source is StreamSource.Hls) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
    return builder.build()
}

/** Поток следующего трека: с первого раза, иначе один повтор со свежей ссылкой через [PRELOAD_RETRY_MS]; null — не вышло. */
internal suspend fun resolveForPreload(resolver: Resolver, track: Track): StreamSource? {
    for (fresh in listOf(false, true)) {
        if (fresh) delay(PRELOAD_RETRY_MS)
        try {
            return resolver(track, fresh, false, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "следующий ${track.ref} не получен (свежая ссылка: $fresh)", e)
        }
    }
    return null
}

/** Почему трек не открылся: название, сервис (чьё имя впереди причины) и сама ошибка — текст строим при показе. */
internal class TrackFailure(val title: String, val service: Service?, val cause: Throwable) {
    fun text(): String = t(
        "Не играет «{title}»: {reason}",
        mapOf("title" to title, "reason" to ServiceErrorText.text(cause, service)),
    )
}
