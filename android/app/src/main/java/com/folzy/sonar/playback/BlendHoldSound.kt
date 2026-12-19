package com.folzy.sonar.playback

import kotlin.math.abs

// Скорость и тон дека после сведения: чистая логика без Android (бывшие `heldDeckSound` / `holdBaseline` /
// `promotedInHold` из `PlaybackService`). B играет на временном коэффициенте перехода; после передачи дека он не
// принимается как скорость пользователя (P0 2026-12-18: иначе следующий трек и план следующего перехода наследовали
// 1.05 / 0.97 / 0.93), а плавно уходит к цели — это делает `BlendRateReturn`. Пока возврат идёт, `applySound` скорость
// не пишет. Менять вместе с iPhone `PlaybackEngine.swift` (`hold(false)`) и ПК `player.svelte.ts` (`applySpeed(true)`).

/** Что делать сервису после `holdRate(false)`. */
internal enum class HoldOutcome {
    /** Дек пришёл с перехода: вернуть его скорость к цели плавно (`BlendRateReturn`, с [HoldResult.speed]). */
    GLIDE,

    /** Дека не принимаем: пусть `applySound` решит, нужно ли писать (скорость разошлась — пишет). */
    WRITE,
}

/** [pitchMismatch] — тон дека не тот, что звучал бы по звуку пользователя: возврат его поправит, в журнал `pitch_mismatch`. */
internal data class HoldResult(val outcome: HoldOutcome, val speed: Double = 0.0, val pitchMismatch: Boolean = false)

internal class BlendHoldSound {
    // Звук пользователя, при котором идёт возврат скорости после сведения: пока он не изменился, `applySound` не пишет
    // (скоростью правит возврат). Сбрасывается на новом треке и при ручной смене скорости или тона.
    private var held: SoundState? = null

    // B стал текущим во время перехода, и состояние `SoundPrefs` сразу после сброса скорости на новом треке
    private var promoted = false
    private var baseline: SoundState? = null

    /** Новый переход: удержание включено. */
    fun onHold() {
        promoted = false
    }

    /** B стал текущим во время перехода; [afterReset] — состояние звука сразу после сброса скорости (точка отсчёта). */
    fun onPromoted(afterReset: SoundState) {
        promoted = true
        baseline = afterReset
    }

    /** Новый трек — скорость 1×; возврат прошлого дека больше не действует. */
    fun onNewTrack() {
        held = null
    }

    /** Нужно ли `applySound` писать скорость и тон в плеер при состоянии [state]. Человек сменил звук — возврат снимается. */
    fun shouldWrite(state: SoundState): Boolean {
        val accepted = held
        if (accepted != null) {
            if (accepted.sameDeckSound(state)) return false
            held = null
        }
        return true
    }

    /**
     * Удержание снято (`hold(false)`). [own] — звук пользователя в `SoundPrefs` (сверяется с точкой отсчёта), [effective] —
     * тот, что должен звучать (`PlaybackService.effectiveSound`: «В темпе трека», комната) — цель возврата и то, с чем
     * `applySound` сравнивает дальше; [deckSpeed] и [deckPitch] — что стоит в `PlaybackParameters` дека. Возврат — только
     * если дек пришёл с перехода (промоут), не в комнате и человек не менял скорость и тон во время перехода (тогда его
     * выбор пишет `applySound`). Временный коэффициент в `SoundPrefs` не попадает.
     */
    fun release(
        own: SoundState, inRoom: Boolean, deckSpeed: Float, deckPitch: Float, effective: SoundState = own,
        explicitTempoExit: Boolean = false,
    ): HoldResult {
        val wasPromoted = promoted
        promoted = false
        if (!wasPromoted || explicitTempoExit || inRoom || baseline?.sameDeckSound(own) != true) {
            held = null
            return HoldResult(HoldOutcome.WRITE)
        }
        val speed = deckSpeed.toDouble().coerceIn(SoundMath.RATE_MIN, SoundMath.RATE_MAX)
        val wantPitch = SoundMath.playbackParams(speed, effective.pitch, effective.pitchLinked).second
        // `applySound` сравнивает уже `effectiveSound` — храним его же, иначе в «В темпе трека» возврат снялся бы сразу
        held = effective
        return HoldResult(HoldOutcome.GLIDE, speed, pitchMismatch = abs(deckPitch - wantPitch) > PITCH_EPS)
    }

    private fun SoundState.sameDeckSound(other: SoundState): Boolean =
        rate == other.rate && deckRate == other.deckRate && pitch == other.pitch && pitchLinked == other.pitchLinked

    private companion object {
        const val PITCH_EPS = 1e-4f
    }
}
