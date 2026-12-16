package com.folzy.sonar.playback

import android.content.Context
import android.content.SharedPreferences
import com.folzy.sonar.playback.fx.EqMath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

// Звук плеера: скорость, тон, эквалайзер. Тон, связь тона со скоростью и эквалайзер общие для всех треков и переживают
// перезапуск: лежат в `SharedPreferences` "player" под ключами iOS (`player.pitch`, `player.pitch_linked`, `audio.eq`,
// `audio.eq_enabled`). Скорость не сохраняется вообще, как на iPhone (`PlaybackEngine.persistTempo` её не пишет,
// `SettingsDefaults+Player.swift`: «скорость на новом треке — 1×»; у ПК свой `player.tempo`): живёт только в памяти,
// при запуске 1×, на каждом новом треке сбрасывается [SoundPrefs.resetRate] (зовёт `PlaybackService`).
// **Менять в обоих местах: iOS PlaybackEngine.swift (`applyTrackSound`, `persistTempo`) и здесь.**
// Сервис (`PlaybackService`) подписан на [state] и применяет его к ExoPlayer и эквалайзеру; экран пишет сюда через
// `PlayerController`. Реверб, пространство и «звук для этого трека» — не делаем.

/** Что слышит слушатель. [semitones] — тон, который звучит (при связи — от скорости). */
data class SoundState(
    val rate: Double = 1.0,
    val pitch: Double = 0.0,
    val pitchLinked: Boolean = false,
    val eqGains: List<Double> = EqMath.flat,
    val eqEnabled: Boolean = true,
    /**
     * Точная скорость дека после сведения (B доигрывает на темпе перехода): [rate] — она же, округлённая до 0.01 для
     * экрана, а план следующего перехода и параметры плеера берут [exactRate]. null — скорость выбрана человеком или 1×.
     */
    val deckRate: Double? = null,
) {
    /** Скорость, с которой дек играет на самом деле. */
    val exactRate: Double get() = deckRate ?: rate

    val semitones: Double get() = if (pitchLinked) SoundMath.linkedSemitones(rate) else pitch
}

/** Куда [SoundPrefs] пишет; в приложении — `SharedPreferences`, в тестах — память. */
interface SoundStore {
    fun getString(key: String): String?

    fun getBoolean(key: String, default: Boolean): Boolean

    fun putString(key: String, value: String)

    fun putBoolean(key: String, value: Boolean)
}

class SharedPrefsSoundStore(private val prefs: SharedPreferences) : SoundStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)

    override fun putString(key: String, value: String) = prefs.edit().putString(key, value).apply()

    override fun putBoolean(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()
}

class SoundPrefs(private val store: SoundStore) {
    private val mutableState = MutableStateFlow(load())

    val state: StateFlow<SoundState> = mutableState.asStateFlow()

    /** Скорость 0.5…2, только в памяти. При связи тон идёт за ней. */
    fun setRate(value: Double) {
        val rate = SoundMath.clampRate(value)
        mutableState.update { it.copy(rate = rate, deckRate = null) }
    }

    /**
     * Скорость, с которой дек реально играет после сведения: B доигрывает на темпе перехода, экран и расчёт следующего
     * перехода должны видеть её, а не 1×. Как `rate = player.defaultRate` в `PlaybackEngine.hold(false)` на iPhone: экран
     * видит округлённую до 0.01, точная — в `deckRate`; никуда не пишется (скорость не хранится).
     */
    fun adoptRate(value: Double) {
        mutableState.update {
            val exact = value.coerceIn(SoundMath.RATE_MIN, SoundMath.RATE_MAX)
            it.copy(rate = SoundMath.clampRate(exact), deckRate = exact)
        }
    }

    /** Новый трек — скорость 1× (как `applyTrackSound` на iPhone). Не пишет в хранилище; при связи тон идёт за ней. */
    fun resetRate() {
        mutableState.update { it.copy(rate = 1.0, deckRate = null) }
    }

    /**
     * Тон в полутонах ±12. При связи со скоростью двигается скорость (как у пластинки) и только в памяти — свой тон не
     * меняется и не пишется (iPhone в этом режиме пишет прежний `player.pitch`); иначе — свой тон, он сохраняется.
     */
    fun setPitch(semitones: Double) {
        val value = SoundMath.clampPitch(semitones)
        val next = mutableState.updateAndGet { now ->
            if (now.pitchLinked) now.copy(rate = SoundMath.rateForLinkedPitch(value, now.rate), deckRate = null) else now.copy(pitch = value)
        }
        if (!next.pitchLinked) store.putString(PITCH_KEY, next.pitch.toString())
    }

    /**
     * Связать тон со скоростью. Отвязали — тон остаётся тем, что звучал (от точной скорости дека, не от округлённой для
     * экрана: после сведения они расходятся), и дальше двигается сам.
     */
    fun setPitchLinked(on: Boolean) {
        val before = mutableState.value
        if (on == before.pitchLinked) return
        val next = before.copy(pitchLinked = on, pitch = if (on) before.pitch else SoundMath.linkedSemitones(before.exactRate))
        mutableState.value = next
        store.putString(PITCH_KEY, next.pitch.toString())
        store.putBoolean(PITCH_LINKED_KEY, on)
    }

    /** Кривая эквалайзера: 12 чисел, лишнее и недостающее приводятся (`EqMath.normalize`). */
    fun setEqGains(gains: List<Double>) {
        val normalized = EqMath.normalize(gains)
        mutableState.update { it.copy(eqGains = normalized) }
        store.putString(EqMath.GAINS_KEY, EqMath.encode(normalized))
    }

    fun setEqEnabled(on: Boolean) {
        mutableState.update { it.copy(eqEnabled = on) }
        store.putBoolean(EqMath.ENABLED_KEY, on)
    }

    private fun load(): SoundState {
        val pitch = store.getString(PITCH_KEY)?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let(SoundMath::clampPitch) ?: 0.0
        return SoundState(
            pitch = pitch,
            pitchLinked = store.getBoolean(PITCH_LINKED_KEY, false),
            eqGains = EqMath.parse(store.getString(EqMath.GAINS_KEY).orEmpty()),
            eqEnabled = store.getBoolean(EqMath.ENABLED_KEY, true),
        )
    }

    companion object {
        const val PREFS_NAME = "player"
        const val PITCH_KEY = "player.pitch"
        const val PITCH_LINKED_KEY = "player.pitch_linked"

        @Volatile
        private var instance: SoundPrefs? = null

        /** Одно хранилище на процесс: сервис и экраны читают и пишут одно и то же. */
        fun of(context: Context): SoundPrefs = instance ?: synchronized(this) {
            instance ?: SoundPrefs(
                SharedPrefsSoundStore(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)),
            ).also { instance = it }
        }
    }
}
