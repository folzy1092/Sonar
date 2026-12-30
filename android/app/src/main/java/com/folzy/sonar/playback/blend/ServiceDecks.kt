package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BLEND_OUTPUT_WAIT_SEC
import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendConsider
import com.folzy.sonar.core.blend.BlendController
import com.folzy.sonar.core.blend.BlendCurrent
import com.folzy.sonar.core.blend.BlendDeckControl
import com.folzy.sonar.core.blend.BlendDeckSnapshot
import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendHost
import com.folzy.sonar.core.blend.BlendLogBudget
import com.folzy.sonar.core.blend.BlendLogLimiter
import com.folzy.sonar.core.blend.BlendNext
import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.core.blend.BlendPrefs
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.BlendSound
import com.folzy.sonar.core.blend.BlendTimer
import com.folzy.sonar.core.blend.BlendTrace
import com.folzy.sonar.core.blend.BlendVocalSnapshot
import com.folzy.sonar.core.blend.finishPendingReleases
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.telemetry.TransitionStat
import com.folzy.sonar.playback.PRELOAD_LEAD_MS
import com.folzy.sonar.playback.PRELOAD_RETRY_MS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Два дека плеера: второй ExoPlayer ждёт следующий трек, перекрёстный фейд (`audio.crossfade`) и сведение
// (`audio.blend`, `BlendController`). Порт того, что в iOS `PlaybackEngine.swift` делают `tick`, `preloadNext`,
// `startCrossfade`, `stopOutgoing` и `extension PlaybackEngine: BlendHost`; ПК — `windows/src/player/blend/*`.
// **Менять во всех местах и в тестах (`ServiceDecksTest` ↔ iOS `PlaybackEngine` ↔ ПК).**
//
// Здесь только решения (когда грузить, когда начать перекрытие, когда отменить, кто главный дек); ExoPlayer, очередь
// и звук — за интерфейсами [DeckPlayer] и [DecksHost], поэтому логика гоняется в юнит-тестах на фейках.
// Изоляция: всё зовётся с главного потока, как контроллер сведения.

/** Числа перекрытия — как `Fades` (`PlayerExtras.swift`) и `PlaybackEngine.tick`. */
internal object CrossfadeMath {
    /** До первого тика дек состояние карточки ещё пустое. Прогноз и сам плеер берут одно решение. */
    fun blendEnabled(enabled: Boolean, party: Boolean, remoteOff: Boolean, locked: Boolean): Boolean =
        (enabled || party) && !remoteOff && !locked

    /** Запасная длина перекрытия, когда кроссфейд не задан, а сведение включено (пара может не сложиться). */
    fun overlapSec(crossfadeSec: Double, blendOn: Boolean): Double =
        if (crossfadeSec > 0) crossfadeSec else if (blendOn) BlendPrefs.CROSSFADE_DEFAULT_SEC else 0.0

    /** Длина наложения: не длиннее трети уходящего и трети следующего трека (короткие не съедаются целиком). */
    fun overlapSpan(seconds: Double, outgoingSec: Double, incomingSec: Double): Double {
        if (seconds <= 0) return 0.0
        var span = seconds
        if (outgoingSec > 0) span = min(span, outgoingSec / 3)
        if (incomingSec > 0) span = min(span, incomingSec / 3)
        return max(0.0, span)
    }

    /** Пора начать перекрытие: до конца (реальных секунд, со скоростью, не меньше 0,5×) не больше [span]. */
    fun shouldStart(durationMs: Long, positionMs: Long, rate: Double, span: Double): Boolean =
        span > 0 && remainingSec(durationMs, positionMs, rate) <= span

    fun remainingSec(durationMs: Long, positionMs: Long, rate: Double): Double =
        (durationMs - positionMs).coerceAtLeast(0L) / MS_IN_SEC / max(rate, MIN_RATE)

    /** Пора готовить следующий во второй дек: до конца меньше `max(30 с, кроссфейд + 10 с)`. */
    fun shouldPrepare(durationMs: Long, positionMs: Long, overlapSec: Double): Boolean =
        durationMs - positionMs < max(PRELOAD_LEAD_MS.toDouble(), (overlapSec + PREPARE_MARGIN_SEC) * MS_IN_SEC)

    /** Равная мощность: нарастание следующего и затухание уходящего — сумма громкостей не проседает в середине. */
    fun crossIn(t: Double): Double = sin(t.coerceIn(0.0, 1.0) * PI / 2)

    fun crossOut(t: Double): Double = cos(t.coerceIn(0.0, 1.0) * PI / 2)

    private const val MS_IN_SEC = 1000.0
    private const val MIN_RATE = 0.5
    private const val PREPARE_MARGIN_SEC = 10.0
}

/** Что дек-менеджер берёт у сервиса: очередь, настройки, загрузку и смену главного плеера. Всё — на главном потоке. */
internal interface DecksHost {
    val currentTrack: Track?

    /** Следующий по очереди сам (без ручного пропуска); null — нет, повтор одного или тот же трек. */
    val upcoming: Track?
    val repeatOne: Boolean

    /** Таймер сна «до конца трека»: следующий не начинается. */
    val endOfTrack: Boolean

    /** Идёт загрузка текущего трека. */
    val isLoading: Boolean
    val blendOn: Boolean

    /** Сведение отключено дистанционно (`RemoteFlags`): контроллер доигрывает уже слышный B, новых планов нет. */
    val blendDisabledRemotely: Boolean get() = false
    val crossfadeSec: Double

    fun blendSettings(): BlendSettings

    /** Свой звук трека B: скорость, тон, связан ли тон со скоростью. */
    fun blendSound(ref: String): BlendSound

    /** Готовый анализ; нет — хозяин ставит трек в очередь анализа и отвечает null. */
    fun analysis(ref: String): BlendAnalysis?

    fun analysisVersion(ref: String): Int? = null

    /** Вокал трека по уже загруженному синхронному тексту (`LyricsStore.blendVocals`); нет текста — null. */
    fun vocals(ref: String, durationMs: Double): BlendVocalSnapshot? = null

    /** Каждый тик со сведением: анализ текущего и следующего заранее, склейка следующего. */
    fun warmUp(current: Track, next: Track?)

    fun keepAnalysis(current: String?, next: String?) {}

    fun nowSec(): Double

    fun after(sec: Double, run: () -> Unit): BlendTimer

    /**
     * Разрешить поток [track], поставить его в [deck] на паузе с [startMs] и дождаться готовности. false — не вышло.
     * [stale] — нужно бросить (дек уже отпустили или трек сменился): тогда в дек ничего не ставить.
     * [beforeMount] вызывается на главном потоке непосредственно перед установкой актуального трека, не во время поиска ссылки.
     */
    suspend fun prepareDeck(
        deck: DeckPlayer, track: Track, startMs: Long, beforeMount: () -> Unit = {}, stale: () -> Boolean,
    ): Boolean

    fun beforeCrossfade(deck: DeckPlayer) {}

    /** Играющий трек дослушан (для истории и волны), вызывается до смены позиции. */
    fun finishPlay()

    /** [main] стал главным: сдвинуть позицию очереди, сбросить скорость, переставить слушатели и сессию. */
    fun promoted(main: DeckPlayer, listenedMs: Double)

    /** Режим перекрытия включили или выключили: подгруженный в плейлист следующий выкинуть или взять заново. */
    fun resyncPreload()

    /** Скоростью дек сейчас правит сведение: не трогать её, пока `on`; на `false` — вернуть выбранную. */
    fun holdRate(on: Boolean)

    /** Состояние сведения поменялось — обновить [BlendUiState] для экранов. */
    fun blendChanged(state: BlendUiState)

    /** Сведение не состоялось — обычный кроссфейд: в суточную сводку для обучения (`TelemetryLive`). */
    fun blendFallback(stat: TransitionStat) {}

    /** Темп трека из анализа, если он уже есть (без запроса анализа): для снимка дека в журнале перехода. */
    fun bpmOf(ref: String): Double? = null

    /** Строка журнала перехода (docs/BLEND_DIAG.md): в приложении — `Log.i`, её читает «Отправить журнал». */
    fun blendLog(line: String) {}
}

/** Что экран сведения читает с плеера (то, что на iPhone — `engine.blend`). */
enum class PlainReason { Pause, Output }

data class PlainTransition(val from: String, val to: String, val reason: PlainReason)

data class BlendUiState(
    val on: Boolean = false,
    val phase: BlendPhase = BlendPhase.IDLE,
    val active: Boolean = false,
    val next: BlendNext? = null,
    val current: BlendCurrent? = null,
    val done: BlendDone? = null,
    val phaseErrMs: Double = 0.0,
    /** Для текущей пары планировщик не нашел подходящего момента. Ошибка загрузки или вывода B — другая причина. */
    val failed: Boolean = false,

    val plain: PlainTransition? = null,
    val canChooseMoment: Boolean = false,
    val canPreview: Boolean = false,
) {
    fun plainReason(a: String?, b: String?): PlainReason? =
        plain?.takeIf { it.from == a && it.to == b }?.reason
}

internal class ServiceDecks(
    private val host: DecksHost,
    private val scope: CoroutineScope,
    first: DeckPlayer,
    second: DeckPlayer,
    logBudget: BlendLogBudget = BlendLogBudget.process,
) {
    /** Дек, который слышно как текущий трек (его плеер — `exo` сервиса). */
    var main: DeckPlayer = first
        private set

    /** Второй дек: ждёт следующий, играет его при перекрытии, отпущенный — пустой. */
    var standby: DeckPlayer = second
        private set

    private class Prepared(val ref: String, val forBlend: Boolean, val durationSec: Double)

    private class Outgoing(val deck: DeckPlayer, val startSec: Double, val span: Double)

    private class FadeIn(val startSec: Double, val span: Double)

    private class FadeProbe(
        val from: String, val to: String, val deck: DeckPlayer, val at: Double, val span: Double, val outgoingDurationMs: Long,
    )

    private val blendHost = BlendHostImpl()
    val blend = BlendController(blendHost).also { it.onFallback = host::blendFallback }

    private var prepared: Prepared? = null
    private var preparingRef: String? = null
    private var prepToken = 0
    private var retryAtSec = Double.NEGATIVE_INFINITY
    private var outgoing: Outgoing? = null
    private var fadeIn: FadeIn? = null
    private var fadeTimer: BlendTimer? = null
    private var fadeProbe: FadeProbe? = null
    private var probeTimer: BlendTimer? = null
    private var failedFade: Pair<String, String>? = null
    private var lastOverlap = false
    private var lastPublished: BlendUiState? = null
    private var lastPublishSec = Double.NEGATIVE_INFINITY

    // журнал перехода (docs/BLEND_DIAG.md): физические деки A и B перехода и их треки — с `TRANSITION_STARTED`
    private var traceA: DeckPlayer? = null
    private var traceB: DeckPlayer? = null
    private var traceTrackA: Track? = null
    private var traceTrackB: Track? = null
    private var traceActiveBefore = TRACE_A
    private val traceReleased = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<DeckPlayer, Boolean>())
    private val traceLimiter = BlendLogLimiter(budget = logBudget)

    // монитор звукового тракта работает ещё ~2 с после конца перехода: дыра в момент передачи дека видна позже события
    private var traceTailUntil = Double.NEGATIVE_INFINITY

    private val bothDecks = listOf(first, second)

    init {
        // реальный вывод звукового тракта: пустой буфер AudioTrack у любого из деков, пока идёт переход
        first.setUnderrunListener { bytes, sinceFeedMs -> onUnderrun(first, bytes, sinceFeedMs) }
        second.setUnderrunListener { bytes, sinceFeedMs -> onUnderrun(second, bytes, sinceFeedMs) }
    }

    /**
     * Внешняя громкость: таймер сна, итоги, затухание офлайна — один множитель на деку (iOS `sleepFactor * recapGain`).
     * Фейд кроссфейда умножается на него, а не затирает.
     */
    var externalGain = 1f
        private set

    /** Скорость деку правит сведение (`BlendHost.hold`). */
    var holdingRate = false
        private set

    /** Начатый переход сведения доигрывает, даже если сведение выключили на ходу (в том числе дистанционно). */
    val overlapSec: Double get() = CrossfadeMath.overlapSec(host.crossfadeSec, host.blendOn || blend.isActive)

    /**
     * Тикеру сервиса нужен частый тик: идёт перекрытие или сведение, либо до старта перекрытия считанные секунды.
     * Иначе хватает редкого (`BUSY_WINDOW_SEC` — запас на период редкого тика).
     */
    fun needsFastTick(rate: Double): Boolean {
        if (fadeProbe != null || outgoing != null || fadeIn != null || blend.isActive) return true
        val overlap = overlapSec
        if (overlap <= 0 || host.repeatOne || host.endOfTrack || host.isLoading) return false
        val duration = main.durationMs
        if (duration <= 0 || prepared == null) return false
        val span = CrossfadeMath.overlapSpan(overlap, duration / MS_IN_SEC, prepared?.durationSec ?: 0.0)
        return CrossfadeMath.shouldStart(duration, main.positionMs, rate, span + BUSY_WINDOW_SEC)
    }

    /** Следующий трек идёт через второй дек, а не через плейлист ExoPlayer. */
    val overlapActive: Boolean get() = overlapSec > 0
    internal val probingNext: Boolean get() = fadeProbe != null
    internal val transferBlocked: Boolean get() = outgoing != null || fadeProbe != null || fadeIn != null ||
        holdingRate || blend.phase != BlendPhase.IDLE

    // MARK: - тик текущего трека

    /** Громкость от сна, итогов или офлайна: главный дек (и уходящий на перекрытии) берут её сразу, фейд — с множителем. */
    fun setExternalGain(gain: Float) {
        externalGain = gain.coerceIn(0f, 1f)
        roomPair?.let { return it.refreshGain() }
        if (fadeIn == null) main.volume = externalGain
        // A DJ envelope lives in DSP, not in player.volume. Both physical decks need the outer gain;
        // an ordinary outgoing deck is set by applyFade(), a pending ordinary B stays muted.
        if (outgoing == null && fadeProbe == null && standby.ref != null) standby.volume = externalGain
        if (fadeIn != null || outgoing != null) applyFade()
    }

    /** Каждый тик играющего трека. true — переход ведёт сведение (обычная подгрузка не нужна). */
    fun tick(rate: Double, linked: Boolean): Boolean {
        if (roomPair != null) return true
        traceGraph(host.nowSec())
        syncMode()
        val track = host.currentTrack
        val durationMs = main.durationMs.takeIf { it > 0 } ?: track?.durationMs?.toLong() ?: 0
        if (host.isLoading || track == null || durationMs <= 0) {
            retainAnalysis()
            return false
        }
        val positionMs = main.positionMs
        val managed = considerBlend(track, positionMs, durationMs, rate, linked)
        // The controller trace only runs during a live transition. A planned/missed moment must
        // reach the player sheet before preroll, including when a pair never enters preroll.
        if (!blend.isActive && blend.phase != BlendPhase.PREROLLING) publish()
        if (managed) return true
        val overlap = overlapSec
        if (overlap <= 0 || host.repeatOne || host.endOfTrack || outgoing != null) return false
        val next = host.upcoming ?: return false
        if (failedFade == (track.ref to next.ref) || blend.failedOutputFor(track.ref, next.ref)) return false
        if (blend.preservesPauseFor(track.ref, next.ref)) return false
        if (CrossfadeMath.shouldPrepare(durationMs, positionMs, overlap)) prepareNext()
        startCrossfadeIfDue(durationMs, positionMs, rate, overlap)
        return false
    }

    private fun syncMode() {
        val overlap = overlapActive
        if (overlap == lastOverlap) return
        lastOverlap = overlap
        // перекрытие включили или выключили: подгруженное в другое место выкидываем и берём заново
        dropPrepared()
        host.resyncPreload()
    }

    private fun considerBlend(track: Track, positionMs: Long, durationMs: Long, rate: Double, linked: Boolean): Boolean {
        val on = host.blendOn && !host.repeatOne && !host.endOfTrack
        val next = host.upcoming
        if (on) host.warmUp(track, next) else host.keepAnalysis(null, null)
        if (host.repeatOne) return false
        return blend.consider(
            BlendConsider(
                a = track.ref, b = next?.ref, deckA = main,
                posMs = positionMs.toDouble(), durMs = durationMs.toDouble(),
                enabled = on && !host.endOfTrack && outgoing == null,
                rateA = rate, linkedA = linked,
            ),
        )
    }

    private fun startCrossfadeIfDue(durationMs: Long, positionMs: Long, rate: Double, overlap: Double) {
        val next = prepared ?: return
        if (!next.forBlend && host.upcoming?.ref != next.ref) {
            dropPrepared()
            return
        }
        if (fadeProbe != null || next.forBlend || standby.ref != next.ref || !standby.isReady) return
        val span = CrossfadeMath.overlapSpan(overlap, durationMs / MS_IN_SEC, next.durationSec)
        if (CrossfadeMath.shouldStart(durationMs, positionMs, rate, span)) startCrossfade(span, durationMs)
    }

    // MARK: - подгрузка во второй дек

    private fun prepareNext() {
        if (prepared != null || preparingRef != null || host.nowSec() < retryAtSec) return
        val next = host.upcoming ?: return
        val token = ++prepToken
        val deck = standby
        preparingRef = next.ref
        scope.launch {
            // Пока ищется источник, старый B может дозвучать. До замены файла завершаем его отложенный сброс:
            // таймер отмененного DJ больше не сможет очистить находящийся в том же физическом деке новый трек.
            val ok = host.prepareDeck(deck, next, 0, beforeMount = blend::finishPendingReleases) { token != prepToken }
            if (token != prepToken) return@launch
            preparingRef = null
            if (host.upcoming?.ref != next.ref) {
                deck.reset()
                return@launch
            }
            if (ok) {
                prepared = Prepared(next.ref, forBlend = false, durationSec = next.durationMs / MS_IN_SEC)
            } else {
                deck.reset()
                retryAtSec = host.nowSec() + PRELOAD_RETRY_MS / MS_IN_SEC
            }
        }
    }

    /** Выкинуть подгруженное во второй дек. Это B сведения — контроллер сам затихает и отпускает его. */
    fun dropPrepared() {
        clearFadeProbe()
        val wasPreparing = preparingRef != null
        prepToken += 1
        preparingRef = null
        val p = prepared
        prepared = null
        when {
            p != null && p.forBlend && blend.phase != BlendPhase.IDLE -> blend.cancel()
            p != null || wasPreparing -> standby.reset()
        }
    }

    // MARK: - кроссфейд

    /** A stays current and audible until the already prepared B advances its new sound output. */
    private fun startCrossfade(span: Double, durationMs: Long) {
        val from = host.currentTrack?.ref ?: return
        val next = prepared ?: return
        if (next.forBlend) return
        val probe = FadeProbe(from, next.ref, standby, host.nowSec(), span, durationMs)
        fadeProbe = probe
        host.beforeCrossfade(standby)
        standby.playForOverlap(probe.to)
        watchFadeProbe(probe)
    }

    /** Returns true only if this probe actually transferred the queue to its verified B. */
    private fun watchFadeProbe(probe: FadeProbe, ended: Boolean = false): Boolean {
        if (fadeProbe !== probe) return false
        if (host.currentTrack?.ref != probe.from || host.upcoming?.ref != probe.to || probe.deck !== standby ||
            host.isLoading || host.repeatOne || host.endOfTrack || !overlapActive
        ) {
            dropPrepared()
            return false
        }
        val spent = host.nowSec() - probe.at
        if (spent >= BLEND_OUTPUT_WAIT_SEC) {
            failedFade = probe.from to probe.to
            dropPrepared()
            return false
        }

        // A late load cannot give us the full configured overlap. Don't discard an already
        // rendering B just because the outgoing tail is shorter than one fade tick.
        val span = min(probe.span - spent, CrossfadeMath.remainingSec(probe.outgoingDurationMs, main.positionMs, main.rate))
        val ready = probe.deck.overlapOutputReady(probe.to)
        if (!ended && (!main.isPlaying || !ready || span <= 0.0)) {
            probeTimer = host.after(FADE_TICK_SEC) { watchFadeProbe(probe) }
            return false
        }
        if (!ready) { // A ended before B produced verified output: let the ordinary loader take over.
            dropPrepared()
            return false
        }

        clearFadeProbe()
        host.finishPlay()
        prepared = null
        val old = main
        swapDecks()
        host.promoted(main, 0.0)
        main.volume = if (ended) externalGain else 0f
        main.unmuteOverlap()
        if (ended) {
            old.reset()
        } else {
            val now = host.nowSec()
            outgoing = Outgoing(old, now, span)
            fadeIn = FadeIn(now, span)
            scheduleFade()
        }
        return true
    }

    private fun clearFadeProbe() {
        probeTimer?.cancel()
        probeTimer = null
        fadeProbe = null
    }

    private fun scheduleFade() {
        fadeTimer?.cancel()
        val span = fadeIn?.span ?: outgoing?.span ?: return
        val step = min(FADE_TICK_SEC, span / 2).coerceAtLeast(1 / MS_IN_SEC)
        fadeTimer = host.after(step) { applyFade() }
    }

    private fun applyFade() {
        // зовут и таймер, и `setExternalGain`: старый отменяем, иначе цепочки таймеров множатся
        fadeTimer?.cancel()
        fadeTimer = null
        val now = host.nowSec()
        fadeIn?.let { fade ->
            val t = if (fade.span > 0) (now - fade.startSec) / fade.span else 1.0
            if (t >= 1) {
                fadeIn = null
                main.volume = externalGain
            } else {
                main.volume = (CrossfadeMath.crossIn(t) * externalGain).toFloat()
            }
        }
        outgoing?.let { out ->
            val t = if (out.span > 0) (now - out.startSec) / out.span else 1.0
            if (t >= 1) stopOutgoing() else out.deck.volume = (CrossfadeMath.crossOut(t) * externalGain).toFloat()
        }
        if (fadeIn != null || outgoing != null) scheduleFade()
    }

    /** Уходящий дек замолкает сразу и отпускается (пауза, перемотка, новый трек). */
    fun stopOutgoing() {
        val out = outgoing ?: return
        outgoing = null
        out.deck.reset()
        if (fadeIn == null) {
            fadeTimer?.cancel()
            fadeTimer = null
        }
    }

    /** Нарастание нового трека отменяется: он дальше играет на полной громкости. */
    private fun cancelFadeIn() {
        if (fadeIn == null) return
        fadeIn = null
        main.volume = externalGain
        if (outgoing == null) {
            fadeTimer?.cancel()
            fadeTimer = null
        }
    }

    private var roomPair: RoomDeckPair? = null

    /** R6 владеет резервной декой до отмены либо снимка с B в качестве текущей записи. */
    suspend fun prepareRoom(
        track: Track, startMs: Long, stale: () -> Boolean, usable: () -> Boolean, canRun: () -> Boolean,
        beforePlay: (DeckPlayer) -> Boolean, promote: (DeckPlayer, Long) -> Unit,
    ): RoomDeckPair? {
        if (stale() || !usable() || host.endOfTrack) return null
        onLoadCurrent()
        blend.finishPendingReleases()
        val b = standby
        val pair = RoomDeckPair(main, b, track.ref, { !host.endOfTrack && usable() }, canRun,
            { externalGain }, host::nowSec) { transfer, heard ->
            roomPair = null
            if (transfer) {
                host.finishPlay()
                swapDecks()
                promote(main, heard)
                standby.reset()
            }
        }
        roomPair = pair
        fun obsolete() = roomPair !== pair || stale() || !usable()
        var retained = false
        try {
            if (!host.prepareDeck(b, track, startMs, {}, ::obsolete) || obsolete() || !pair.valid) return null
            if (!beforePlay(b)) return null
            retained = true
            return pair
        } finally {
            if (!retained) pair.close()
        }
    }

    private fun swapDecks() {
        val old = main
        main = standby
        standby = old
    }

    // MARK: - события плеера (точки отмены — как в iOS PlaybackEngine)

    /** Пауза: уходящий затихает сразу; B уже текущий — довести переход, иначе часы перехода и B на паузу. */
    fun onPause() {
        roomPair?.pause()
        if (fadeProbe != null) dropPrepared()
        stopOutgoing()
        cancelFadeIn() // without the outgoing deck the remaining track must resume at its normal gain
        if (blend.phase == BlendPhase.PROMOTING) blend.abort() else blend.pause()
        publish()
    }

    fun onTransportChanged(playWhenReady: Boolean, suppressed: Boolean) {
        if (playWhenReady && !suppressed) onResume() else onPause()
    }

    fun onResume() {
        // Возврат фокуса после ручной паузы и play во время звонка сами по себе
        // не разрешают второму деку играть. Дождёмся фактического старта основного.
        if (main.isPlaying) blend.resume()
    }

    /** «Следующий» при идущем сведении переводит на B. true — команда обработана. */
    fun onNext(): Boolean = blend.isActive && blend.finishNow()

    /** A доиграл посреди сведения — сразу на B. true — обработано. */
    fun onItemEnded(): Boolean {
        // STATE_ENDED can beat the next 50 ms probe callback. Re-check the actual output now,
        // never the ready flag; returning true prevents the service from resolving B again.
        fadeProbe?.let { return watchFadeProbe(it, ended = true) }
        return blend.finishNow()
    }

    /**
     * Перемотка текущего на [positionMs]: уходящий замолкает, сведение отменено, нарастание снято, время файла для DSP
     * переякорено (иначе кривые перехода считались бы от старой позиции).
     */
    private data class RequestedPreview(val plan: BlendNext, val positionMs: Long)
    private var requestedPreview: RequestedPreview? = null

    private fun clearPreview() {
        requestedPreview = null
        blend.clearPreviewPreference()
    }

    fun onSeek(positionMs: Long) {
        if (fadeProbe != null) dropPrepared()
        main.anchorTo(positionMs)
        stopOutgoing()
        val preview = requestedPreview
        clearPreview()
        if (preview != null && positionMs == preview.positionMs && acceptsPreview(preview.plan)) {
            blend.cancelForPreview(preview.plan, positionMs)
        } else blend.cancel()
        cancelFadeIn()
        publish()
    }

    /** Новый трек загружается обычным путём (выбрали сами, ушло по ошибке): всё второе — в покой. */
    fun onLoadCurrent() {
        clearPreview()
        roomPair?.close()
        retainAnalysis()
        failedFade = null
        blend.clearOutputFallback()
        blend.abort()
        dropPrepared()
        stopOutgoing()
        cancelFadeIn()
        publish()
    }

    /** Таймер «до конца трека» включили: следующий не начинается, уходящий замолкает. */
    fun onSleepEndOfTrack() {
        clearPreview()
        roomPair?.close()
        host.keepAnalysis(null, null)
        dropPrepared()
        stopOutgoing()
    }

    /** Очередь или повтор поменялись: подгруженное во второй дек не то, что играет следом, — выкинуть. */
    fun onQueueChanged() {
        clearPreview()
        retainAnalysis()
        val expected = prepared?.ref ?: preparingRef
        if (expected != null && (host.upcoming?.ref != expected || host.repeatOne)) dropPrepared()
        // PLANNED has no prepared B yet; a paused player won't get a tick to invalidate this pair.
        if (blend.phase == BlendPhase.PLANNED && !planMatchesQueue()) blend.cancel("очередь_изменена")
        publish()
    }

    private fun retainAnalysis() {
        val current = host.currentTrack?.ref
        if (current == null || !host.blendOn || host.repeatOne || host.endOfTrack) host.keepAnalysis(null, null)
        else host.keepAnalysis(current, host.upcoming?.ref)
    }

    /** Ошибка плеера [deck]. true — сведение или перекрытие обработали её сами. */
    fun onDeckError(deck: DeckPlayer): Boolean {
        roomPair?.close()
        if (blend.onDeckError(deck)) return true
        if (deck !== standby || (prepared == null && preparingRef == null)) return false
        fadeProbe?.let { failedFade = it.from to it.to }
        dropPrepared()
        retryAtSec = host.nowSec() + PRELOAD_RETRY_MS / MS_IN_SEC
        return true
    }

    // MARK: - команды сведения с экрана

    /** «Свести сейчас». */

    private fun planMatchesQueue(): Boolean = blend.next?.let {
        !host.repeatOne && it.from == host.currentTrack?.ref && it.to == host.upcoming?.ref
    } == true

    private fun acceptsPreview(expected: BlendNext): Boolean =
        host.blendOn && !host.blendDisabledRemotely && !host.endOfTrack && !host.isLoading &&
            planMatchesQueue() && blend.next == expected && blend.pair?.let { it.deckA === main && it.durationA == main.durationMs.toDouble() } == true

    /** UI commands cannot alter the preroll or a live transition. */
    fun another(expected: BlendNext): Boolean {
        if (!acceptsPreview(expected) || !blend.another(expected)) return false
        clearPreview()
        publish()
        return true
    }

    fun preview(expected: BlendNext, duration: Long, seek: (Long) -> Unit): Boolean {
        if (!acceptsPreview(expected)) return false
        val ms = blend.previewAtMs(expected)?.takeIf { it in 0 until duration } ?: return false
        requestedPreview = RequestedPreview(expected, ms)
        // The reservation belongs to this synchronous app-looper seek, not to an arbitrary later event.
        // If a discontinuity is delivered after this call returns, it takes the existing ordinary-seek path.
        try { seek(ms) } finally { requestedPreview = null }
        return true
    }

    fun release() {
        clearPreview()
        roomPair?.close()
        host.keepAnalysis(null, null)
        if (fadeProbe != null) dropPrepared() else clearFadeProbe()
        fadeTimer?.cancel()
        fadeTimer = null
        blend.abort()
    }

    fun snapshot(): BlendUiState {
        val track = host.currentTrack
        val upcoming = host.upcoming
        val next = blend.next
        return BlendUiState(
            on = host.blendOn,
            phase = blend.phase,
            active = blend.isActive,
            next = next,
            canChooseMoment = next?.let { acceptsPreview(it) && blend.canChooseMoment(it) } == true,
            canPreview = next?.let { acceptsPreview(it) && blend.canPreviewMoment(it) } == true,
            current = blend.current,
            done = blend.done,
            phaseErrMs = blend.phaseErrMs,
            failed = track != null && upcoming != null && blend.noMomentFor(track.ref, upcoming.ref),
            plain = when {
                track == null || upcoming == null -> null
                blend.preservesPauseFor(track.ref, upcoming.ref) ->
                    PlainTransition(track.ref, upcoming.ref, PlainReason.Pause)
                blend.failedOutputFor(track.ref, upcoming.ref) || failedFade == (track.ref to upcoming.ref) ->
                    PlainTransition(track.ref, upcoming.ref, PlainReason.Output)
                else -> null
            },
        )
    }

    private fun publish() {
        val state = snapshot()
        if (state == lastPublished) return
        lastPublished = state
        host.blendChanged(state)
    }

    // MARK: - хозяин сведения

    private inner class BlendHostImpl : BlendHost {
        override fun now(): Double = host.nowSec()

        override fun after(sec: Double, run: () -> Unit): BlendTimer = host.after(sec, run)

        override fun settings(): BlendSettings = host.blendSettings()

        override fun disabledRemotely(): Boolean = host.blendDisabledRemotely

        override fun analysis(ref: String): BlendAnalysis? = host.analysis(ref)

        override fun analysisVersion(ref: String) = host.analysisVersion(ref)

        override fun vocals(ref: String, durationMs: Double): BlendVocalSnapshot? = host.vocals(ref, durationMs)

        override fun sound(ref: String): BlendSound = host.blendSound(ref)

        override fun load(ref: String, startSec: Double, done: (BlendDeckControl?) -> Unit) {
            val next = host.upcoming?.takeIf { it.ref == ref }
            if (next == null) {
                done(null)
                return
            }
            dropPrepared()
            stopOutgoing()
            val token = ++prepToken
            val deck = standby
            preparingRef = next.ref
            scope.launch {
                val ok = host.prepareDeck(deck, next, (max(0.0, startSec) * MS_IN_SEC).toLong()) { token != prepToken }
                if (token != prepToken) {
                    done(null)
                    return@launch
                }
                preparingRef = null
                if (!ok || host.upcoming?.ref != next.ref) {
                    deck.reset()
                    done(null)
                    return@launch
                }
                prepared = Prepared(next.ref, forBlend = true, durationSec = next.durationMs / MS_IN_SEC)
                deck.volume = externalGain
                done(deck)
            }
        }

        override fun promote(deck: BlendDeckControl, listenedMs: Double) {
            val next = prepared
            if (next == null || !next.forBlend || deck !== standby) return
            host.finishPlay()
            prepared = null
            swapDecks()
            host.promoted(main, listenedMs)
            main.volume = externalGain
            publish()
        }

        override fun release(deck: BlendDeckControl) {
            val target = deck as? DeckPlayer ?: return
            // текущий трек не трогаем: отпускают только ушедший A или так и не ставший текущим B
            if (target === main) return
            if (target === standby && prepared?.forBlend == true) prepared = null
            val started = host.nowSec()
            // Сначала тишина и пауза, потом `blendStart(null)`: он кладёт цепочку в обход (громкость 1) — пока дек ещё играет,
            // между этими вызовами процессор мог отдать блок уходящего A на полной громкости (щелчок после промоута).
            target.volume = 0f
            target.pause()
            target.blendStart(null, 0.0)
            val traced = blend.traceActive && target === traceA
            if (traced) traceEvent("PROMOTE_OLD_DECK_STOPPED", "op=${opMs(started)}")
            target.reset()
            traceReleased.add(target)
            if (traced) traceEvent("PROMOTE_OLD_DECK_RELEASED", "op=${opMs(started)}")
        }

        override fun hold(on: Boolean) {
            if (on == holdingRate) return
            holdingRate = on
            host.holdRate(on)
        }

        override fun trace() {
            val now = host.nowSec()
            traceGraph(now)
            if (now - lastPublishSec < PUBLISH_EVERY_SEC) return
            lastPublishSec = now
            publish()
        }

        override fun blendEvent(name: String, extra: String) = traceEvent(name, extra)
    }

    // MARK: - журнал перехода (docs/BLEND_DIAG.md)

    /** Строка журнала от хозяина звука (не событие контроллера): пишется, только пока идёт переход. */
    fun note(name: String, extra: String) {
        if (blend.traceActive) traceEvent(name, extra)
    }

    private fun opMs(since: Double): Long = Math.round(max(0.0, host.nowSec() - since) * MS_IN_SEC)

    private fun label(deck: DeckPlayer): String = if (deck === traceB) TRACE_B else TRACE_A

    /** Сбросы цепочки звука посреди игры (запись `PlaybackParameters` на играющем деке): раз в тик контроллера. */
    private fun traceGraph(now: Double) {
        if (!tracing(now)) return
        for (deck in bothDecks) {
            val resets = deck.takeGraphResets()
            if (resets > 0) traceEvent("AUDIO_GRAPH_RESET", "deck=${label(deck)} resets=$resets")
        }
    }

    private fun tracing(now: Double): Boolean = blend.traceActive || now < traceTailUntil

    private fun onUnderrun(deck: DeckPlayer, bytes: Int, sinceFeedMs: Long) {
        if (!tracing(host.nowSec())) return
        traceEvent("AUDIO_UNDERRUN", "deck=${label(deck)} bytes=$bytes ms_since_feed=$sinceFeedMs")
    }

    /** Строка журнала перехода: `BLEND <EVENT> id=… +ms op=… active=… decks=… | A: … | B: … [| extra]`. */
    private fun traceEvent(name: String, extra: String) {
        if (name == "TRANSITION_STARTED") {
            traceA = main
            traceB = standby
            traceTrackA = host.currentTrack
            traceTrackB = host.upcoming
            traceActiveBefore = TRACE_A
            traceReleased.clear()
            // сбросы цепочки между переходами не наблюдали (`tracing` молчит) и они копились: новая точка отсчёта,
            // иначе первый тик перехода выдаст чужой `AUDIO_GRAPH_RESET`
            bothDecks.forEach { it.takeGraphResets() }
        }
        val now = host.nowSec()
        if (name == "TRANSITION_COMPLETED" || name == "TRANSITION_FAILED") traceTailUntil = now + TRACE_TAIL_SEC
        // прогресс, остановки и дыры звука могут сыпаться пачкой — режем; события перехода идут всегда
        val noisy = name in NOISY_EVENTS
        if (!traceLimiter.allow(now, noisy)) return
        val (op, rest) = BlendTrace.splitOp(extra)
        val activeAfter = if (main === traceB) TRACE_B else TRACE_A
        val a = snapshot(traceA, traceTrackA)
        val b = snapshot(traceB, traceTrackB)
        val dropped = if (noisy) traceLimiter.takeDropped() else 0
        val tail = if (dropped > 0) "$rest dropped=$dropped".trim() else rest
        val line = BlendTrace.line(
            name, blend.traceId, Math.round((now - blend.traceStartedAt) * MS_IN_SEC).toInt(), op,
            traceActiveBefore, activeAfter, listOf(a, b).count { it.playing },
            BlendTrace.describe(a), BlendTrace.describe(b), tail,
        )
        traceLimiter.charge(BlendLogBudget.sizeOf(line))
        host.blendLog(line)
        traceActiveBefore = activeAfter
    }

    /** Снимок физического дека с треком [track] (без секретов и ссылок потока). */
    private fun snapshot(deck: DeckPlayer?, track: Track?): BlendDeckSnapshot {
        if (deck == null || track == null) return BlendDeckSnapshot()
        val base = BlendDeckSnapshot(
            title = track.title.takeIf { it.isNotBlank() }, artist = track.artist.takeIf { it.isNotBlank() },
            ref = track.ref, bpm = host.bpmOf(track.ref),
        )
        // в деке нет трека перехода (его отпустили или он ещё не загружен)
        if (deck.ref != track.ref) return base.copy(state = if (deck in traceReleased) "released" else "none")
        val dur = deck.durationMs
        return base.copy(
            pos = deck.positionMs / MS_IN_SEC, dur = if (dur > 0) dur / MS_IN_SEC else null,
            rate = deck.rate, vol = deck.volume.toDouble(), state = deck.traceState, playing = deck.isPlaying,
        )
    }

    private companion object {
        const val TRACE_A = "A"
        const val TRACE_B = "B"
        const val TRACE_TAIL_SEC = 2.0
        val NOISY_EVENTS = setOf("TRANSITION_CROSSFADE_PROGRESS", "DECK_STALL", "AUDIO_UNDERRUN", "AUDIO_GRAPH_RESET")
        const val FADE_TICK_SEC = 0.05
        const val MS_IN_SEC = 1000.0
        const val PUBLISH_EVERY_SEC = 0.25

        /** Быстрый тик включается за столько секунд до старта перекрытия: хватает на период редкого тика и подготовку. */
        const val BUSY_WINDOW_SEC = 1.0
    }
}
