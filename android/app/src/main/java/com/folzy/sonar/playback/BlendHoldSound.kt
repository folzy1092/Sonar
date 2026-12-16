package com.folzy.sonar.playback

import kotlin.math.abs

// Скорость и тон дека после сведения: чистая логика без Android (бывшие `heldDeckSound` / `holdBaseline` /
// `promotedInHold` из `PlaybackService`). Порт `PlaybackEngine.hold(false)` на iPhone: B доигрывает трек на темпе, на
// котором его свели, и `PlaybackParameters` на единственном слышимом деке не пишется — каждая запись сливает цепочку
// звука (дыра ~100 мс). Менять в двух местах: iPhone `PlaybackEngine.swift` и здесь.

/** Что делать сервису после `holdRate(false)`. */
internal enum class HoldOutcome {
    /** Скорость дека принята как есть ([HoldResult.speed]): показать её (`SoundPrefs.adoptRate`), в плеер не писать. */
    ADOPTED,

    /** Дека не принимаем: пусть `applySound` решит, нужно ли писать (скорость разошлась — пишет). */
    WRITE,

    /** Тон дека не совпал с тоном звука пользователя, а дек играет: не пишем, в журнал `pitch_mismatch`. */
    MISMATCH_PLAYING,
}

internal data class HoldResult(val outcome: HoldOutcome, val speed: Double = 0.0)

internal class BlendHoldSound {
    // Скорость и тон, которые дек принял после сведения: состояние `SoundPrefs`, при котором они приняты. Пока оно не
    // изменилось, скорость и тон не пишем. Сбрасывается на новом треке и при ручной смене скорости или тона.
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

    /** Новый трек — скорость 1×; принятая после сведения скорость дека больше не действует. */
    fun onNewTrack() {
        held = null
    }

    /** Нужно ли `applySound` писать скорость и тон в плеер при состоянии [state]. Человек сменил звук — принятое снимается. */
    fun shouldWrite(state: SoundState): Boolean {
        val accepted = held
        if (accepted != null) {
            if (accepted.sameDeckSound(state)) return false
            held = null
        }
        return true
    }

    /**
     * Удержание снято (`hold(false)`). [own] — звук пользователя сейчас, [deckSpeed] и [deckPitch] — что стоит в
     * `PlaybackParameters` дека, [deckPlaying] — дек играет. Принимаем дек, только если он пришёл с перехода (промоут),
     * не в комнате и человек не менял скорость и тон во время перехода; при этом тон дека должен быть тем, что звучал бы
     * по звуку пользователя (`SoundMath.playbackParams`): иначе записать тон — наш долг, но не на играющем деке.
     */
    fun release(own: SoundState, inRoom: Boolean, deckSpeed: Float, deckPitch: Float, deckPlaying: Boolean): HoldResult {
        val wasPromoted = promoted
        promoted = false
        if (!wasPromoted || inRoom || baseline?.sameDeckSound(own) != true) {
            held = null
            return HoldResult(HoldOutcome.WRITE)
        }
        val speed = deckSpeed.toDouble().coerceIn(SoundMath.RATE_MIN, SoundMath.RATE_MAX)
        val wantPitch = SoundMath.playbackParams(speed, own.pitch, own.pitchLinked).second
        if (abs(deckPitch - wantPitch) > PITCH_EPS) {
            if (!deckPlaying) {
                held = null
                return HoldResult(HoldOutcome.WRITE)
            }
            // на играющем деке запись — обрыв звука: оставляем как есть до следующей смены звука человеком
            held = own
            return HoldResult(HoldOutcome.MISMATCH_PLAYING, speed)
        }
        // принятое состояние — до записи в `SoundPrefs`: подписчик на него может сработать сразу, внутри `adoptRate`
        held = own.copy(rate = SoundMath.clampRate(speed), deckRate = speed)
        return HoldResult(HoldOutcome.ADOPTED, speed)
    }

    private fun SoundState.sameDeckSound(other: SoundState): Boolean =
        rate == other.rate && deckRate == other.deckRate && pitch == other.pitch && pitchLinked == other.pitchLinked

    private companion object {
        const val PITCH_EPS = 1e-4f
    }
}
