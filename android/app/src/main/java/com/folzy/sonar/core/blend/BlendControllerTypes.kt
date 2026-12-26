package com.folzy.sonar.core.blend

import com.folzy.sonar.core.telemetry.TransitionStat
import com.folzy.sonar.playback.SoundMath

// Типы контроллера сведения (docs/BLEND.md §6, §13) — порт верхней части
// `ios/Sonar/Core/Blend/BlendController.swift` ↔ типы и `BlendSettings` / `BlendHost` из
// `windows/src/player/blend/controller.svelte.ts`; менять во всех местах и в тестах. Интерфейсы — без Android API:
// реальный дек на ExoPlayer и плеер-хозяин подключаются отдельно.
//
// Изоляция: всё, что здесь, зовётся с одного потока (главного) — как `@MainActor` на iPhone. Контроллер, дек и
// хозяин потокобезопасными не делаются; звуковой поток дека читает только `BlendDeckAutomation`, у которого
// свой владелец.

enum class BlendPhase { IDLE, PLANNED, PREROLLING, RUNNING, PROMOTING, FALLBACK }

/** Свой звук трека (`track_pref.sound`): скорость, тон в полутонах, связана ли высота со скоростью. */
data class BlendSound(val rate: Double, val pitch: Double, val linked: Boolean) {
    /**
     * Множитель частоты своего тона для `PlaybackParameters.pitch` дека: связанный тон идёт за скоростью (его ставит
     * `preservesPitch = false`), у несвязанного — свой. Совпадает с тем, что пишет `SoundFx.apply`, — тогда тон дека
     * совпадает с тоном пользователя, и возврат скорости после передачи (`BlendRateReturn`) не дёргает тон.
     */
    val pitchRatio: Double get() = if (linked) 1.0 else SoundMath.pitchRatio(pitch)

    companion object {
        val none = BlendSound(rate = 1.0, pitch = 0.0, linked = false)
    }
}

/** Отложенный вызов хозяина; `cancel` снимает его, если ещё не сработал. */
interface BlendTimer {
    fun cancel()
}

/** Дек плеера глазами контроллера: элемент со временем и скоростью плюс цепочка сведения. */
interface BlendDeckControl {
    var currentTime: Double
    var rate: Double

    /** Скорость без смены высоты (у связанного трека — как пластинка). */
    var preservesPitch: Boolean
    val isPaused: Boolean
    val isActuallyPlaying: Boolean get() = !isPaused

    /**
     * Свой (несвязанный) тон дека, множитель частоты: действует при `preservesPitch = true`. Ставится вместе со скоростью,
     * пока дек тихий, — слышимому деку параметры уже не пишем (запись `PlaybackParameters` = обрыв звука).
     */
    var ownPitchRatio: Double
        get() = 1.0
        set(_) {}

    fun play()

    fun pause()

    /** Start B muted and arm an output check for this exact item, after the optional final seek. */
    fun playForOverlap(ref: String, startSec: Double? = null)

    /** New PCM and an advancing player, not a loudness test or a successful call to play(). */
    fun overlapOutputReady(ref: String): Boolean

    fun unmuteOverlap()

    /** Новая программа кривых (null — дек снова обычный). */
    fun blendStart(program: BlendDeckProgram?, echoDelaySec: Double)

    fun blendRamp(ramp: BlendRamp)

    /** Сдвиг тона сведения, множитель частоты. */
    fun blendShift(ratio: Double)

    /** Перемотка B в фазу: провал громкости (отдельно от кривых и рамп), перемотка на `sec`, громкость назад. */
    fun blendSeek(toSec: Double)
}

interface BlendHost {
    /** Монотонные часы, с. */
    fun now(): Double

    fun after(sec: Double, run: () -> Unit): BlendTimer

    fun settings(): BlendSettings

    /** Готовый анализ или null (тогда хозяин сам ставит трек в очередь анализа). */
    fun analysis(ref: String): BlendAnalysis?

    /** Версия уже загруженной карты. Только память, без постановки в очередь. */
    fun analysisVersion(ref: String): Int? = null

    fun sound(ref: String): BlendSound

    /** Загрузить трек во второй дек на паузе с позиции `startSec`; null — не вышло. */
    fun load(ref: String, startSec: Double, done: (BlendDeckControl?) -> Unit)

    /** B стал текущим; он играет уже `listenedMs`. */
    fun promote(deck: BlendDeckControl, listenedMs: Double)

    /** Дек больше не нужен: остановить (хвост эха уже отзвучал или срезан рампой). */
    fun release(deck: BlendDeckControl)

    /** Выравниватель громкости не трогает деки, пока идёт переход. */
    fun hold(on: Boolean)

    /** Каждый тик контроллера (50 мс): хозяин собирает данные звукового тракта (`AUDIO_UNDERRUN`, `AUDIO_GRAPH_RESET`). */
    fun trace()

    /**
     * Событие перехода (docs/BLEND_DIAG.md): [name] — `TRANSITION_STARTED`, `PROMOTE_COMPLETED`, `DECK_STALL` …;
     * [extra] — поля через пробел, первым идёт `op=<мс>` (сколько длилась операция). ID перехода и время от его начала
     * хозяин берёт у контроллера (`traceId`, `traceStartedAt`), снимок деков дописывает сам. По умолчанию — ничего.
     */
    fun blendEvent(name: String, extra: String) {}

    /**
     * Сведение отключено дистанционно (`RemoteFlags`, docs/RELIABILITY_7.md п. 6): уже слышный B в фазе преролла доигрывает,
     * тихий снимается, план заново не строится. Ручное выключение сюда не относится. По умолчанию — нет.
     */
    fun disabledRemotely(): Boolean = false

    /**
     * Где поют в треке [ref] длиной [durationMs] — по уже загруженному синхронному тексту (`LyricsStore.blendVocals`).
     * null — текста нет: «После вокала» ищется только по звуку. По умолчанию — null.
     */
    fun vocals(ref: String, durationMs: Double): BlendVocalSnapshot? = null
}

/** Что плеер знает на каждом тике текущего трека. */
data class BlendConsider(
    val a: String,
    val b: String?,
    val deckA: BlendDeckControl,
    val posMs: Double,
    val durMs: Double,
    val enabled: Boolean,
    val rateA: Double,
    val linkedA: Boolean,
    val tempoTarget: BlendFixedTempoTarget? = null,
)

data class BlendCurrent(val from: String, val to: String, val plan: TransitionPlan)

data class BlendNext(
    val from: String,
    val to: String,
    val plan: TransitionPlan,
    /** Место в топе планировщика, с 1. */
    val rank: Int,
    val total: Int,
    val durationMs: Double? = null,
    val overlapMs: Double? = null,
)

data class BlendDone(
    val from: String,
    val to: String,
    val kind: BlendKind,
    /** Сведения для суточной сводки (`DailySummary`, RELEASE_1.0 §Д); у `BlendDone` без плана (тесты) — пустые. */
    val stat: TransitionStat = TransitionStat.none,
)
