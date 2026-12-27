package com.folzy.sonar.playback.blend

import com.folzy.sonar.playback.privateListening
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.folzy.sonar.core.blend.BlendController
import com.folzy.sonar.core.blend.BlendDeckControl
import com.folzy.sonar.core.blend.BlendDeckProgram
import com.folzy.sonar.core.blend.BlendRamp
import com.folzy.sonar.core.blend.BlendRenderWatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Дек сведения поверх одного ExoPlayer (docs/BLEND.md §13): время, скорость и высота — у плеера, кривые перехода —
// в `BlendDeckDsp`, который стоит в аудио-тракте этого плеера. Порт `ios/Sonar/Playback/BlendPlayerDeck.swift`;
// **менять во всех местах: iOS `BlendPlayerDeck.swift`, ПК `windows/src/player/blend/*`.**
//
// Отличия от iPhone: у HLS на Android процессор тоже работает, поэтому отдельного «только громкость» для него нет.
// Провал громкости перед перемоткой — через `ExoPlayer.volume` (он действует уже после буфера AudioTrack, а процессор
// успевает обработать звук на буфер вперёд), см. [blendSeek].
// Всё зовётся с главного потока.

/** Дек глазами `ServiceDecks`: то, что нужно от плеера, без ExoPlayer — под фейки в тестах. */
internal interface DeckPlayer : BlendDeckControl {
    /** Позиция воспроизведения, мс. */
    val positionMs: Long

    /** Длительность, мс; < 0 — неизвестна. */
    val durationMs: Long

    /** Громкость плеера (поверх неё — кривые процессора). */
    var volume: Float

    /** ref загруженного трека (`MediaItem.mediaId`); null — пусто. */
    val ref: String?

    /** Трек загружен и готов играть. */
    val isReady: Boolean

    /** Играет прямо сейчас. */
    val isPlaying: Boolean

    override val isActuallyPlaying: Boolean get() = isPlaying

    /** Время файла для процессора после перемотки, сделанной не нами (пользователь, уведомление): якорь на [positionMs]. */
    fun anchorTo(positionMs: Long)

    /** Дек отпущен: стоп, трека нет, обычный звук без кривых. */
    fun reset()

    /** Состояние дека словами для журнала перехода: `playing`, `paused`, `buffering`, `waiting(<причина>)`, `stopped`. */
    val traceState: String get() = if (isPlaying) "playing" else if (isPaused) "paused" else "waiting(-)"

    /**
     * Сколько раз с прошлого вызова цепочка звука дека сбрасывалась посреди игры без нашей перемотки
     * (`AUDIO_GRAPH_RESET`): так видна запись `PlaybackParameters` на играющем деке. Главный поток.
     */
    fun takeGraphResets(): Int = 0

    /** Пустой буфер AudioTrack (`AnalyticsListener.onAudioUnderrun`): сколько байт буфера и сколько мс с последней подачи. */
    fun setUnderrunListener(listener: ((bytes: Int, sinceFeedMs: Long) -> Unit)?) {}
}

@UnstableApi
internal class BlendPlayerDeck(
    val exo: ExoPlayer,
    val dsp: BlendDeckDsp,
    private val scope: CoroutineScope,
    private val clock: () -> Double = { System.nanoTime() / NANOS_IN_SEC },
    private val canPlay: () -> Boolean = { true },
) : DeckPlayer {
    private var seekToken = 0
    private var dipped = false
    private var savedVolume = 1f
    private var seekJob: Job? = null
    private var pitchPreserved = true
    private var outputProbe: OutputProbe? = null
    private var overlapMuted = false
    private var overlapVolume = 1f
    private var outputBlockedUntilSeek = false

    private class OutputProbe(
        val item: MediaItem,
        val position: Long,
        val blocks: Long,
        val epoch: Int,
        val seek: Boolean,
    )
    private var ownPitch = 1.0
    private val renderWatch = BlendRenderWatch()
    private var underrunListener: ((Int, Long) -> Unit)? = null

    init {
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                underrunListener?.invoke(bufferSize, elapsedSinceLastFeedMs)
            }
        })
    }

    override fun setUnderrunListener(listener: ((bytes: Int, sinceFeedMs: Long) -> Unit)?) {
        underrunListener = listener
    }

    override fun takeGraphResets(): Int = renderWatch.resetsMidPlay(dsp.resets, exo.isPlaying, clock())

    override val traceState: String
        get() = when {
            exo.isPlaying -> "playing"
            exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED -> "stopped"
            !exo.playWhenReady -> "paused"
            exo.playbackState == Player.STATE_BUFFERING -> "buffering"
            else -> "waiting(${suppressionName(exo.playbackSuppressionReason)})"
        }

    private fun suppressionName(reason: Int): String = when (reason) {
        Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS -> "focus"
        Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT -> "output"
        else -> "-"
    }

    override val positionMs: Long get() = exo.currentPosition.coerceAtLeast(0)

    override val durationMs: Long get() = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: -1

    override var volume: Float
        get() = if (overlapMuted) overlapVolume else if (dipped) savedVolume else exo.volume
        set(value) {
            if (overlapMuted) overlapVolume = value
            else if (dipped) savedVolume = value
            else exo.volume = value
        }

    override val ref: String? get() = exo.currentMediaItem?.mediaId

    override val isReady: Boolean get() = exo.playbackState == Player.STATE_READY

    override val isPlaying: Boolean get() = exo.isPlaying

    override var currentTime: Double
        get() = positionMs / MS_IN_SEC
        set(value) {
            val ms = (value.coerceAtLeast(0.0) * MS_IN_SEC)
            renderWatch.noteSeek(clock())
            exo.seekTo(ms.toLong())
            // якорь — после `seekTo`: `onPositionDiscontinuity` приходит синхронно, а сброс звука в процессоре — позже
            dsp.anchor(ms)
        }

    override fun anchorTo(positionMs: Long) {
        // перемотка, сделанная не нами (пользователь, уведомление): сброс цепочки после неё ожидаем
        renderWatch.noteSeek(clock())
        dsp.anchor(positionMs.coerceAtLeast(0).toDouble())
    }

    override var rate: Double
        get() = exo.playbackParameters.speed.toDouble()
        set(value) = applyParams(value, pitchPreserved)

    override var preservesPitch: Boolean
        get() = pitchPreserved
        set(value) {
            pitchPreserved = value
            applyParams(rate, value)
        }

    override var ownPitchRatio: Double
        get() = ownPitch
        set(value) {
            ownPitch = value
            applyParams(rate, pitchPreserved)
        }

    override val isPaused: Boolean get() = !exo.playWhenReady

    // B мог начать звучать до переключения режима и до передачи основной деки.
    var playPrivacy: Long? = null
        private set
    private var started = false
    private fun playDeck() {
        if (!started) {
            started = true
            playPrivacy = privateListening.mark()
        }
        exo.play()
    }

    override fun play() { if (canPlay()) playDeck() }

    override fun pause() = exo.pause()

    override fun playForOverlap(ref: String, startSec: Double?) {
        if (!canPlay()) return
        val item = exo.currentMediaItem ?: return
        if (item.mediaId != ref) return
        overlapVolume = volume
        overlapMuted = true
        exo.volume = 0f
        val startMs = startSec?.let { (it * MS_IN_SEC).toLong().coerceAtLeast(0) }
        val seek = startMs != null && kotlin.math.abs(startMs - positionMs) > MIN_EXTRA_SEEK_MS
        // A paused or newly buffering deck needs a fresh baseline without another seek.
        // Do not discard an outstanding seek barrier when restarting an existing probe.
        val waitingOnFlush = outputProbe?.takeIf { it.seek && it.epoch == dsp.resets }
        if (seek || !outputBlockedUntilSeek) {
            val baseline = if (seek) checkNotNull(startMs) else maxOf(positionMs, waitingOnFlush?.position ?: 0L)
            armOutput(baseline, seek || waitingOnFlush != null)
        }
        if (seek) currentTime = checkNotNull(startMs) / MS_IN_SEC
        playDeck()
    }

    private fun armOutput(position: Long, seek: Boolean) {
        outputBlockedUntilSeek = false
        outputProbe = exo.currentMediaItem?.let {
            OutputProbe(it, position, dsp.renderedBlocks, dsp.resets, seek)
        }
    }

    override fun overlapOutputReady(ref: String): Boolean {
        if (!canPlay()) return false
        val probe = outputProbe ?: return false
        val blocks = dsp.renderedBlocks
        val epoch = dsp.resets
        val renderedAt = dsp.renderedAtNanos
        val fresh = renderedAt != Long.MIN_VALUE && System.nanoTime() - renderedAt <= MAX_PCM_AGE_NANOS
        return fresh && !outputBlockedUntilSeek && !dipped && ref == probe.item.mediaId &&
            exo.currentMediaItem === probe.item && exo.isPlaying &&
            positionMs >= probe.position + MIN_OUTPUT_POSITION_MS && blocks > probe.blocks &&
            (!probe.seek || epoch != probe.epoch) && dsp.renderedEpoch == epoch
    }

    override fun unmuteOverlap() {
        if (!overlapMuted || !canPlay()) return
        overlapMuted = false
        volume = overlapVolume
    }

    override fun blendStart(program: BlendDeckProgram?, echoDelaySec: Double) {
        if (program != null) syncPosition()
        dsp.start(program, echoDelaySec)
    }

    override fun blendRamp(ramp: BlendRamp) = dsp.ramp(ramp)

    override fun blendShift(ratio: Double) = dsp.setShift(ratio)

    /**
     * Перемотка в фазу: громкость плеера в ноль → через `DIP_SEC` перемотка точно (`seekTo` в ExoPlayer — точная по
     * умолчанию). Громкость вернет контроллер после подтверждения вывода нового участка.
     */
    override fun blendSeek(toSec: Double) {
        outputBlockedUntilSeek = true
        seekToken += 1
        val token = seekToken
        if (!overlapMuted) {
            overlapVolume = volume
            overlapMuted = true
        }
        if (!dipped) {
            savedVolume = 0f
            dipped = true
        }
        exo.volume = 0f
        val seekRef = ref
        seekJob?.cancel()
        seekJob = scope.launch {
            delay((BlendController.DIP_SEC * MS_IN_SEC).toLong())
            if (token != seekToken) return@launch
            // за 10 мс в деке мог оказаться другой трек (плеер сервиса ставит его мимо нас): не перематываем чужой
            if (ref != seekRef) {
                endDip(token)
                return@launch
            }
            armOutput((toSec * MS_IN_SEC).toLong().coerceAtLeast(0), seek = true)
            currentTime = toSec
            delay(SEEK_SETTLE_MS)
            endDip(token)
        }
    }

    private fun endDip(token: Int) {
        if (token != seekToken || !dipped) return
        dipped = false
        exo.volume = savedVolume
    }

    /** Плеер упал на этом треке (после [load] — повод бросить ожидание). */
    val hasFailed: Boolean get() = exo.playerError != null

    /**
     * Поставить трек на паузе с [startMs]: свежий звук без кривых, громкость полная; время файла для процессора
     * называем сразу — он возьмёт его на первом же блоке.
     */
    fun load(item: MediaItem, startMs: Long) {
        started = false
        playPrivacy = null
        outputProbe = null
        overlapMuted = false
        outputBlockedUntilSeek = false
        renderWatch.noteSeek(clock())
        seekToken += 1
        seekJob?.cancel()
        seekJob = null
        dipped = false
        exo.playWhenReady = false
        dsp.start(null, 0.0)
        dsp.setShift(1.0)
        dsp.anchor(startMs.coerceAtLeast(0).toDouble())
        exo.volume = 1f
        exo.playbackParameters = PlaybackParameters.DEFAULT
        pitchPreserved = true
        ownPitch = 1.0
        exo.repeatMode = Player.REPEAT_MODE_OFF
        exo.setMediaItem(item, startMs.coerceAtLeast(0))
        exo.prepare()
    }

    override fun reset() {
        outputProbe = null
        overlapMuted = false
        outputBlockedUntilSeek = false
        renderWatch.noteSeek(clock())
        seekToken += 1
        seekJob?.cancel()
        seekJob = null
        if (dipped) exo.volume = savedVolume
        dipped = false
        dsp.start(null, 0.0)
        dsp.setShift(1.0)
        exo.stop()
        exo.clearMediaItems()
        exo.volume = 1f
        exo.playbackParameters = PlaybackParameters.DEFAULT
        pitchPreserved = true
        ownPitch = 1.0
    }

    /**
     * Процессор считает время файла сам, и после неразмеченной перемотки или бесшовного перехода он мог сбиться.
     * Расхождение с плеером больше буфера звука — ставим точку отсчёта по позиции плеера плюс типичную задержку
     * вывода.
     */
    private fun syncPosition() {
        val dspMs = dsp.positionMs
        val playerMs = positionMs.toDouble()
        val ahead = dspMs - playerMs
        if (dspMs.isNaN() || ahead < -SYNC_BEHIND_MS || ahead > SYNC_AHEAD_MS) dsp.anchor(playerMs + OUTPUT_LATENCY_MS)
    }

    private fun applyParams(rate: Double, preservesPitch: Boolean) {
        val speed = rate.toFloat()
        // тон: связанный идёт за скоростью, иначе — свой (как `SoundMath.playbackParams`, чтобы `SoundFx.apply` ничего не дописывал)
        val params = PlaybackParameters(speed, if (preservesPitch) ownPitch.toFloat() else speed)
        if (exo.playbackParameters != params) exo.playbackParameters = params
    }

    private companion object {
        const val MS_IN_SEC = 1000.0
        const val NANOS_IN_SEC = 1_000_000_000.0
        const val SEEK_SETTLE_MS = 80L
        const val MIN_OUTPUT_POSITION_MS = 12L
        const val MIN_EXTRA_SEEK_MS = 20L
        // AudioTrack can buffer hundreds of ms, so do not equate time between callbacks with a stall.
        const val MAX_PCM_AGE_NANOS = 800_000_000L

        /** Процессор опережает плеер на буфер вывода: до этого — норма. */
        const val SYNC_AHEAD_MS = 3_000.0
        const val SYNC_BEHIND_MS = 200.0
        const val OUTPUT_LATENCY_MS = 150.0
    }
}
