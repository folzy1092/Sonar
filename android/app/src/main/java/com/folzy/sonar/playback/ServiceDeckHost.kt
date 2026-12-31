package com.folzy.sonar.playback

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.SonarApp
import com.folzy.sonar.playback.blend.CrossfadeMath
import com.folzy.sonar.core.account.DeepAccess
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendCoroutineTimer
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.BlendSound
import com.folzy.sonar.core.blend.BlendTimer
import com.folzy.sonar.core.blend.BlendVocalSnapshot
import com.folzy.sonar.core.flags.FeatureFlags
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.telemetry.TransitionStat
import com.folzy.sonar.playback.blend.BlendAnalysisHub
import com.folzy.sonar.playback.blend.BlendPlayerBridge
import com.folzy.sonar.playback.blend.BlendPlayerDeck
import com.folzy.sonar.playback.blend.BlendStitchCache
import com.folzy.sonar.playback.blend.BlendStitchPlan
import com.folzy.sonar.playback.blend.BlendUiState
import com.folzy.sonar.playback.blend.DeckPlayer
import com.folzy.sonar.playback.blend.DecksHost
import com.folzy.sonar.playback.blend.DecksPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Что [com.folzy.sonar.playback.blend.ServiceDecks] берёт у [PlaybackService]: очередь, настройки, анализ, загрузку во
 * второй дек и смену главного плеера. Как `ServiceSleep.kt` — тонкая прослойка, правила живут в `ServiceDecks`.
 * Порт `extension PlaybackEngine: BlendHost` (iOS `PlaybackEngine.swift`); менять во всех местах.
 */
@UnstableApi
internal class ServiceDeckHost(
    private val service: PlaybackService,
    private val scope: CoroutineScope,
    private val prefs: DecksPrefs,
) : DecksHost {
    private val stitches by lazy { BlendStitchCache(File(service.cacheDir, BlendAnalysisHub.STITCH_DIR)) }

    override val currentTrack: Track? get() = service.currentTrack

    override val upcoming: Track?
        get() {
            if (repeatOne || !service.canPrepareNext()) return null
            val target = QueueMath.nextPos(service.pos, service.order.size, service.repeat, manual = false) ?: return null
            if (target == service.pos) return null
            return service.order.getOrNull(target)?.let { service.tracks.getOrNull(it) }
        }

    override val repeatOne: Boolean get() = service.hasLyricsLoop || service.repeat == RepeatMode.One

    override val endOfTrack: Boolean get() = SleepStore.state.value?.isEndOfTrack == true

    override val isLoading: Boolean get() = service.loading

    // «Свести в сет» включает сведение на время сета, даже если в настройках оно выключено (`audio.blend || party.isActive`).
    // Отключено дистанционно (`core/flags/RemoteFlags.kt`) — не включается совсем: идущий переход контроллер доводит сам
    // (`BlendController.consider` для начатого перехода не смотрит на `enabled`), музыка идёт, настройка не меняется.
    override val blendOn: Boolean
        get() = CrossfadeMath.blendEnabled(prefs.blendEnabled, SonarApp.blendParty.isActive,
            blendDisabledRemotely, DeepAccess.locked(SonarDeep.mine(SonarApp.account.user)))

    override val blendDisabledRemotely: Boolean get() = SonarApp.remoteFlags.isOff(FeatureFlags.BLEND)

    override val crossfadeSec: Double get() = prefs.crossfadeSec

    override fun blendSettings(): BlendSettings = BlendPlayerBridge.settings(prefs, SonarApp.blendRatings)

    override fun blendSound(ref: String): BlendSound {
        val state = SoundPrefs.of(service).state.value
        return BlendSound(rate = 1.0, pitch = state.pitch, linked = state.pitchLinked)
    }

    override fun analysis(ref: String): BlendAnalysis? = SonarApp.blend.forPlayback(ref)

    override fun analysisVersion(ref: String) = SonarApp.blend.peek(ref)?.version

    // «После вокала»: только уже загруженный текст — сеть ради сведения не трогаем
    override fun vocals(ref: String, durationMs: Double): BlendVocalSnapshot? =
        SonarApp.lyrics.blendVocals(ref, durationMs)

    private var following = false

    override fun keepAnalysis(current: String?, next: String?) {
        if (!following) return
        SonarApp.blend.follow(current, next, requestNew = false)
        following = current != null
    }

    override fun warmUp(current: Track, next: Track?) {
        val hub = SonarApp.blend
        following = true
        hub.follow(current.ref, next?.ref)
        if (next == null) return
        // анализ следующего уже был, а склеенного файла нет — склеить, чтобы дек играл файл, а не HLS
        hub.prefetchStitch(next)
    }

    override fun nowSec(): Double = SystemClock.elapsedRealtimeNanos() / NANOS_IN_SEC

    override fun after(sec: Double, run: () -> Unit): BlendTimer = BlendCoroutineTimer(scope, sec, run)

    override fun beforeCrossfade(deck: DeckPlayer) {
        (deck as? BlendPlayerDeck)?.let { service.prepareCrossfadeSound(it.exo) }
    }

    override suspend fun prepareDeck(
        deck: DeckPlayer, track: Track, startMs: Long, beforeMount: () -> Unit, stale: () -> Boolean,
    ): Boolean {
        if (!service.canPrepareNext()) return false
        val player = deck as? BlendPlayerDeck ?: return false
        val pin = SonarApp.library.source(track.ref)
        val censor = SonarApp.censorYandex().takeIf { track.ref.startsWith("ym:") }
        fun editionCurrent() = censor == null || censor == SonarApp.censorYandex()
        val resolver = localFirst(PlaybackService.resolve, AppLocalSources)
        val raw = resolveForPreload(resolver, track) ?: return false
        if (stale() || !editionCurrent() || pin != SonarApp.library.source(track.ref)) return false
        val source = withStitch(track, raw, fresh = false)
        val cover = AppLocalSources.coverOffMain(track)
        if (stale() || !editionCurrent() || !service.canPrepareNext() || pin != SonarApp.library.source(track.ref) ||
            OfflineFlag.isOn && !source.url.startsWith("file:")) return false
        beforeMount()
        if (stale() || !editionCurrent() || !service.canPrepareNext()) return false
        player.load(service.mediaWithSignal(track, source, cover), startMs)
        return awaitReady(player) { stale() || !editionCurrent() }
    }

    private suspend fun awaitReady(player: BlendPlayerDeck, stale: () -> Boolean): Boolean {
        var waited = 0L
        while (waited < READY_TIMEOUT_MS) {
            if (stale()) return false
            if (player.isReady) return true
            if (player.hasFailed) return false
            delay(READY_POLL_MS)
            waited += READY_POLL_MS
        }
        return false
    }

    /** Со сведением SoundCloud играет склеенный файл (`BlendStitchCache`), если он есть: сеть и локальные файлы — как были. */
    suspend fun withStitch(track: Track, source: StreamSource, fresh: Boolean): StreamSource {
        if (service.inRoom || !blendOn || !source.url.startsWith("http")) return source
        // Склейка исходного SoundCloud не заменяет явно выбранный другой сервис.
        val pin = SonarApp.library.source(track.ref)
        if (pin != null && pin != ServiceRegistry.serviceOf(track.ref)) return source
        val file = withContext(Dispatchers.IO) { stitches.localFile(track.ref, touch = true) }
        return BlendStitchPlan.source(track.ref, blendOn = true, fresh = fresh, stitched = file) ?: source
    }

    override fun finishPlay() = service.endListening(manualSkip = false)

    override fun promoted(main: DeckPlayer, listenedMs: Double) {
        service.onDecksPromoted(main as BlendPlayerDeck, listenedMs.toLong())
    }

    override fun resyncPreload() = service.resyncPreloaded()

    override fun holdRate(on: Boolean) = service.holdRate(on)

    override fun blendChanged(state: BlendUiState) = PlaybackService.publishBlend(state)

    override fun blendFallback(stat: TransitionStat) = SonarApp.telemetry.blendFallback(stat)

    override fun bpmOf(ref: String): Double? = SonarApp.blend.peek(ref)?.bpm

    // журнал переходов (docs/BLEND_DIAG.md): в `Log`, его читает «Отправить журнал» (`ReportLog`); ссылок потока и токенов тут нет
    override fun blendLog(line: String) {
        Log.i(BLEND_TAG, line)
    }

    private companion object {
        const val NANOS_IN_SEC = 1_000_000_000.0
        const val BLEND_TAG = "SonarBlend"
        const val READY_TIMEOUT_MS = 10_000L
        const val READY_POLL_MS = 100L
    }
}
