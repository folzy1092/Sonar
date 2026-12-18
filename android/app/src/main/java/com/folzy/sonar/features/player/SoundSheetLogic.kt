package com.folzy.sonar.features.player

import com.folzy.sonar.playback.SoundMath
import com.folzy.sonar.playback.SoundState
import java.util.Locale
import kotlin.math.abs

// Логика листа «Звук» без Compose (под JVM-тест) — порт `SpeedSheet` из `ios/Sonar/Features/Player/FullPlayerView.swift`:
// пресеты скорости, подписи («1.25×», «+1.5 st»), что показано, пока тянут линейку. **Менять в обоих местах: ПК
// (`SpeedButton.svelte`), iOS, Android.** Реверб, пространство, таймер сна и «звук для этого трека» на Android не делаем.

object SoundSheetLogic {
    /** Кнопки скорости. */
    val PRESETS: List<Double> = listOf(0.75, 1.0, 1.25, 1.5, 2.0)

    /** Шаг кнопок тона ± — полтона. */
    const val PITCH_STEP = 0.5

    /** Линейка скорости: шаг 0.01, среднее деление — каждые 0.05, подпись — каждые 0.25 (индексы делений). */
    const val RATE_STEP = 0.01
    const val RATE_MEDIUM = 5
    const val RATE_MAJOR = 25

    private const val PRESET_EPS = 0.005

    /** 1 → «1.0×», 1.25 → «1.25×», 1.5 → «1.5×», 0.75 → «0.75×» (`SpeedSheet.label`). */
    fun rateLabel(rate: Double): String {
        val text = String.format(Locale.ROOT, "%.2f", rate)
        return (if (text.endsWith("0")) text.dropLast(1) else text) + "×"
    }

    /** Подпись кнопки-пресета и деления линейки: 1 → «1×», 0.75 → «0.75×», 1.5 → «1.5×» (`%g×`). */
    fun presetLabel(value: Double): String = (if (value % 1.0 == 0.0) value.toInt().toString() else value.toString().trimEnd('0')) + "×"

    /** −1.5 → «−1.5 st», 0 → «0 st», 2 → «+2.0 st» (`SpeedSheet.pitchLabel`). */
    fun pitchLabel(semitones: Double): String {
        val value = SoundMath.roundHalfAway(semitones * 10) / 10
        if (value == 0.0) return "0 st"
        return (if (value > 0) "+" else "−") + String.format(Locale.ROOT, "%.1f", abs(value)) + " st"
    }

    /** Какой пресет подсвечен: тот, что равен текущей скорости; между пресетами — никакой. */
    fun selectedPreset(rate: Double): Double? = PRESETS.firstOrNull { abs(it - rate) < PRESET_EPS }

    /**
     * Скорость на экране: тянут линейку — то, что под пальцем; иначе то, что дек играет прямо сейчас (после сведения он
     * ещё несколько секунд на коэффициенте перехода, [heard]); иначе выбранная.
     */
    fun shownRate(sound: SoundState, rateDrag: Double?, heard: Double? = null): Double = rateDrag ?: heard ?: sound.rate

    /** Тон на экране: при связи со скоростью и тянут скорость — тон из неё вживую, иначе тон плеера. */
    fun shownSemitones(sound: SoundState, rateDrag: Double?): Double =
        if (sound.pitchLinked && rateDrag != null) SoundMath.linkedSemitones(rateDrag) else sound.semitones

    /** Кнопка тона ±: на [direction] шагов по полтона от того, что звучит (при связи этим двигается скорость). */
    fun steppedPitch(sound: SoundState, direction: Int): Double = SoundMath.clampPitch(sound.semitones + direction * PITCH_STEP)
}
