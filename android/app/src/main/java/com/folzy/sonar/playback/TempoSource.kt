package com.folzy.sonar.playback

import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.library.ArtistLevel
import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.providers.GVideo
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

internal fun tempoEligible(track: Track) = track.available && track.ref.isNotBlank() &&
    track.ref !in SonarApp.library.disliked.value && track.ref !in SonarApp.removedTracks.refs.value &&
    ArtistPrefs.level(SonarApp.artistPrefs.prefs.value, track) != ArtistLevel.Never

/** Проверяем B тем же источником Media3, не останавливая A и не занимая его подготовленный второй дек.
 * Плеер без аудиофокуса, play не вызывается. При отмене освобождается и сетевой источник. */
@androidx.annotation.OptIn(UnstableApi::class)
internal suspend fun confirmTempoSource(context: Context, seed: Track, stream: SharedAudio): Boolean {
    val http = DefaultDataSource.Factory(context, OkHttpDataSource.Factory(GVideo.rangeClient(Http.client)))
    val probe = ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(http)).build()
    try {
        return suspendCancellableCoroutine { result ->
            probe.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (!result.isActive) return
                    val status = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                    if (status != null && status in 400..499) result.resume(false)
                    else if (error.cause is IOException) result.resumeWithException(IOException(error))
                    else result.resume(false)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!result.isActive) return
                    if (playbackState == Player.STATE_READY) result.resume(probe.currentMediaItem?.mediaId == seed.ref)
                    if (playbackState == Player.STATE_ENDED) result.resume(false)
                }
            })
            probe.setMediaItem(mediaItemOf(seed, stream.source))
            probe.prepare()
        }
    } finally {
        probe.release()
    }
}
