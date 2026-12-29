@file:androidx.media3.common.util.UnstableApi

package com.folzy.sonar.playback

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountDevice
import com.folzy.sonar.core.account.Audience
import com.folzy.sonar.core.account.DevicePlatform
import com.folzy.sonar.core.account.PrivacyKey
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.GVideo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

internal fun AccountDevice.canReceive() = !current && id.isNotBlank() && when (platform) {
    DevicePlatform.Ios, DevicePlatform.Windows, DevicePlatform.MacOS, DevicePlatform.Android -> true
    DevicePlatform.Browser, DevicePlatform.Other -> false
}

internal data class HandoffAnchor(
    val owner: Long, val epoch: Long, val queue: Long, val index: Int, val ref: String?, val intent: Long,
) {
    companion object {
        fun capture(state: PlaybackState, intent: Long) = HandoffAnchor(
            state.accountGeneration, state.timelineEpoch, state.queueLayoutEpoch, state.pos, state.current?.ref, intent,
        )
    }
}

internal class AndroidHandoff(private val app: SonarApp, private val generation: Long, private val user: String) {
    private val privacy = privateListening.mark()
    private val account = SonarApp.account
    private fun owner() = account.ownerGeneration.value == generation && account.user?.id == user
    private fun allowed() = owner() && privateListening.publicSince(privacy) && !OfflineFlag.isOn && PlaybackCommands.forwarder?.isActive != true &&
        SonarApp.buildPlaybackAllowed() && PrivacyKey.audience(SonarApp.privacy.value("privacy.now_playing")) != Audience.Nobody

    val exchange = HandoffExchange(call = { request ->
        check(request.action == "cancel" || request.action == "status" || allowed())
        val session = checkNotNull(account.sessionForOwner(generation, user))
        val reply = app.apiClient.sendForSession(
            "POST", "player/handoff", HandoffReply.serializer(), session,
            Json.encodeToJsonElement(HandoffRequest.serializer(), request),
        )
        check(owner())
        reply
    }, now = SystemClock::elapsedRealtime)

    private fun anchor() = HandoffAnchor.capture(PlaybackService.state.value, PlaybackCommands.intentGeneration)

    fun sender(device: AccountDevice): HandoffSender? {
        if (!allowed() || !device.canReceive() || device !in account.devices.value || device.id == account.deviceId) return null
        val service = PlaybackCommands.handoffService() ?: return null
        val item = service.currentTrack ?: return null
        if (!privateListening.publicSince(PlaybackService.state.value.visibilityMark) || !item.available || service.handoffBlocked || SonarApp.music.fallbackState.route(item.ref) != null) return null
        val source = service.exo
        val card = HandoffCard(item.ref, item.title, item.artist, item.durationMs, item.explicit)
        val token = anchor()
        fun matches() = owner() && PlaybackCommands.handoffService() === service && service.exo === source &&
            token == anchor() && token.owner == PlaybackCommands.accountGeneration && source.currentMediaItem?.mediaId == card.ref
        if (!card.valid() || !card.compatible(source.duration) || !source.isPlaying ||
            source.currentMediaItem?.localConfiguration?.uri?.scheme !in setOf("https", "http")) return null
        return object : HandoffSender {
            override val track = card
            private var at: Long? = null
            override fun position(): Long? {
                if (!matches() || !allowed() || service.handoffBlocked || !source.isPlaying ||
                    !card.compatible(source.duration) || SonarApp.music.fallbackState.route(card.ref) != null) return null
                return source.currentPosition.takeIf { it in 0 until minOf(source.duration, card.durationMs.toLong()) }
            }

            override fun pause(): Long? {
                val position = position() ?: return null
                service.pause()
                if (source.playWhenReady) return null
                at = position
                return position
            }

            override fun stillPaused() = at != null && matches() && !source.playWhenReady
            override fun restore() {
                if (stillPaused() && PlaybackCommands.forwarder?.isActive != true && SonarApp.buildPlaybackAllowed()) {
                    at = null
                    service.resume()
                }
            }
        }
    }

    fun receiver(): HandoffReceiver = object : HandoffReceiver {
        private var initial: HandoffAnchor? = null
        private var service: PlaybackService? = null
        private var audio: SharedAudio? = null
        private var card: HandoffCard? = null
        private val result = CompletableDeferred<Boolean>()
        private var silenced = false
        private val initialIntent = PlaybackCommands.intentGeneration

        private fun accepts(target: PlaybackService) = allowed() && !target.handoffBlocked &&
            PlaybackCommands.handoffService() === target && initial == anchor() && initialIntent == PlaybackCommands.intentGeneration

        override suspend fun prepare(track: HandoffCard): Long? {
            if (!allowed() || !track.valid()) return null
            PlayerController.ensureService()
            val target = withTimeoutOrNull(6_000L) {
                while (PlaybackCommands.handoffService() == null) delay(50)
                PlaybackCommands.handoffService()
            } ?: return null
            service = target
            initial = anchor()
            if (!accepts(target)) return null
            // Прямой запрос по исходному ref. Не применять закреплённую подмену, подбор или отрывок.
            val stream = SonarApp.music.stream(track.ref, fresh = true)
            if (!accepts(target)) return null
            val http = DefaultDataSource.Factory(app, OkHttpDataSource.Factory(GVideo.rangeClient(Http.client)))
            val probe = ExoPlayer.Builder(app).setMediaSourceFactory(DefaultMediaSourceFactory(http)).build()
            try {
                // Отдельный дек не получает фокус и не меняет текущую очередь.
                probe.playWhenReady = false
                probe.setMediaItem(mediaItemOf(track.track(), stream))
                probe.prepare()
                while (probe.playbackState != Player.STATE_READY) {
                    if (!accepts(target) || probe.playerError != null || probe.playbackState == Player.STATE_ENDED) return null
                    delay(50)
                }
                if (!accepts(target) || probe.currentMediaItem?.mediaId != track.ref || !probe.isCurrentMediaItemSeekable ||
                    !track.compatible(probe.duration)) return null
                card = track
                audio = SharedAudio(track.ref, user, stream, via = null)
                return probe.duration
            } finally { probe.release() }
        }

        override suspend fun start(position: Long): Boolean {
            val target = service ?: return false
            val prepared = audio ?: return false
            val expected = card ?: return false
            if (!accepts(target)) return false
            target.startShared(expected.track(), prepared, result, transferMs = position)
            return result.await() && playing()
        }

        override fun playing(): Boolean {
            val target = service ?: return false
            return allowed() && target === PlaybackCommands.handoffService() && target.ownsHandoff(result) &&
                target.exo.isPlaying && target.exo.currentMediaItem?.mediaId == card?.ref && card?.compatible(target.exo.duration) == true
        }

        override fun silence() {
            val target = service ?: return
            if (target === PlaybackCommands.handoffService() && target.ownsHandoff(result)) {
                silenced = true
                target.exo.pause()
            }
        }

        override fun finish(confirmed: Boolean) {
            val target = service ?: return
            if (target !== PlaybackCommands.handoffService() || !target.ownsHandoff(result)) return
            val success = confirmed && allowed()
            target.finishShared(result, success, confirmed = success)
            if (silenced && success && initialIntent == PlaybackCommands.intentGeneration) target.resume()
        }
    }
}
