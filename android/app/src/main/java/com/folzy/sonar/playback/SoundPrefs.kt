package com.folzy.sonar.playback

import android.content.Context
import android.content.SharedPreferences
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.playback.fx.HeadphoneProfile
import com.folzy.sonar.playback.fx.SpaceParams
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

// Звук плеера: скорость, тон, эквалайзер. Тон, связь тона со скоростью и эквалайзер общие для всех треков и переживают
// перезапуск: лежат в `SharedPreferences` "player" под ключами iOS (`player.pitch`, `player.pitch_linked`, `audio.eq`,
// `audio.eq_enabled`). Скорость не сохраняется вообще, как на iPhone (`PlaybackEngine.persistTempo` её не пишет,
// `SettingsDefaults+Player.swift`: «скорость на новом треке — 1×»; у ПК свой `player.tempo`): живёт только в памяти,
// при запуске 1×. Очередь «В темпе трека» переносит выбранную скорость на следующие записи до выхода.
// **Менять в обоих местах: iOS PlaybackEngine.swift (`applyTrackSound`, `persistTempo`) и здесь.**
// Сервис (`PlaybackService`) подписан на [state] и применяет его к ExoPlayer и эквалайзеру; экран пишет сюда через
// `PlayerController`. Локальные слои эквалайзера вычисляет EqProfiles.

internal fun SoundState.forNextTrack(tempoSelection: Boolean): SoundState =
    if (tempoSelection) this else copy(rate = 1.0, deckRate = null)

/** Что слышит слушатель. [semitones] — тон, который звучит (при связи — от скорости). */
data class SoundState(
    val rate: Double = 1.0,
    val pitch: Double = 0.0,
    val pitchLinked: Boolean = false,
    val eqGains: List<Double> = EqMath.flat,
    val eqEnabled: Boolean = true,
    /**
     * Промежуточная скорость при возврате после сведения (`BlendRateReturn`).
     * Не сохраняется. Подбор по звучанию её не задаёт.
     */
    val deckRate: Double? = null,
    val eqHeadroom: Boolean = false,
    val normalized: Boolean = false,
    val reverb: Double = 0.0,
    val space: Int = 0,
    val headphones: HeadphoneProfile? = null,
    val headphoneOn: Boolean = true,
) {
    internal fun gated(locked: Boolean): SoundState =
        if (locked && (reverb != 0.0 || space >= 3)) copy(reverb = 0.0, space = if (space >= 3) 0 else space) else this

    val compensateEq: Boolean get() = eqHeadroom && eqEnabled && !normalized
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

    internal val profiles = EqProfiles(store, mutableState.value.eqGains, writeBase = { normalized ->
        LocalSettings.drop(EqMath.GAINS_KEY)
        store.putString(EqMath.GAINS_KEY, EqMath.encode(normalized))
    }, publish = { gains -> mutableState.update { it.copy(eqGains = gains) } })

    /** Скорость 0.5…2, только в памяти. При связи тон идёт за ней. */
    fun setRate(value: Double) {
        val rate = SoundMath.clampRate(value)
        mutableState.update { it.copy(rate = rate, deckRate = null) }
    }

    /** Новый трек — скорость 1× (как `applyTrackSound` на iPhone). Не пишет в хранилище; при связи тон идёт за ней. */
    fun resetRate(tempoSelection: Boolean = false) {
        mutableState.update { it.forNextTrack(tempoSelection) }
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
        if (!next.pitchLinked) store.putString(PITCH_KEY, next.pitch.toString()).also { LocalSettings.drop(PITCH_KEY) }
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
        store.putString(PITCH_KEY, next.pitch.toString()).also { LocalSettings.drop(PITCH_KEY) }
        LocalSettings.drop(PITCH_LINKED_KEY)
        store.putBoolean(PITCH_LINKED_KEY, on)
    }

    /** Кривая эквалайзера: 12 чисел, лишнее и недостающее приводятся (`EqMath.normalize`). */
    fun setEqGains(gains: List<Double>) {
        profiles.edit(gains)
    }

    fun setEqHeadroom(on: Boolean) {
        LocalSettings.drop(HEADROOM_KEY)
        mutableState.update { it.copy(eqHeadroom = on) }
        store.putBoolean(HEADROOM_KEY, on)
    }

    fun setEqEnabled(on: Boolean) {
        mutableState.update { it.copy(eqEnabled = on) }
        LocalSettings.drop(EqMath.ENABLED_KEY)
        store.putBoolean(EqMath.ENABLED_KEY, on)
    }

    fun setSpace(value: Int) {
        val space = value.coerceIn(0, SpaceParams.MAX)
        LocalSettings.drop(SPACE_KEY)
        store.putString(SPACE_KEY, space.toString())
        mutableState.update { it.copy(space = space) }
    }

    fun setReverb(value: Double) {
        if (!value.isFinite()) return
        val amount = kotlin.math.round(value.coerceIn(0.0, 1.0) * 100) / 100
        LocalSettings.drop(REVERB_KEY)
        store.putString(REVERB_KEY, amount.toString())
        mutableState.update { it.copy(reverb = amount) }
    }

    internal fun setHeadphones(value: HeadphoneProfile) {
        store.putString(HeadphoneProfile.KEY, value.encode())
        store.putBoolean(HeadphoneProfile.ON, true)
        mutableState.update { it.copy(headphones = value, headphoneOn = true) }
    }

    internal fun setHeadphoneOn(value: Boolean) {
        store.putBoolean(HeadphoneProfile.ON, value)
        mutableState.update { it.copy(headphoneOn = value) }
    }

    internal fun reloadProfile() {
        val next = load()
        profiles.reload(next.eqGains)
        mutableState.update { next.copy(rate = it.rate, deckRate = it.deckRate, eqGains = it.eqGains) }
    }

    private fun load(): SoundState {
        val pitch = LocalSettings[PITCH_KEY] as? Double ?: store.getString(PITCH_KEY)?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let(SoundMath::clampPitch) ?: 0.0
        fun number(key: String) = ((LocalSettings[key] as? Number)?.toDouble() ?: store.getString(key)?.toDoubleOrNull())
            ?.takeIf { it.isFinite() } ?: 0.0
        return SoundState(
            reverb = number(REVERB_KEY).coerceIn(0.0, 1.0),
            space = number(SPACE_KEY).toInt().coerceIn(0, SpaceParams.MAX),
            headphones = HeadphoneProfile.stored(store.getString(HeadphoneProfile.KEY)),
            headphoneOn = store.getBoolean(HeadphoneProfile.ON, true),
            pitch = pitch,
            pitchLinked = LocalSettings[PITCH_LINKED_KEY] as? Boolean ?: store.getBoolean(PITCH_LINKED_KEY, false),
            eqGains = EqMath.parse(LocalSettings[EqMath.GAINS_KEY] as? String ?: store.getString(EqMath.GAINS_KEY).orEmpty()),
            eqHeadroom = LocalSettings[HEADROOM_KEY] as? Boolean ?: store.getBoolean(HEADROOM_KEY, false),
            normalized = LocalSettings["audio.normalize"] as? Boolean ?: store.getBoolean("audio.normalize", false),
            eqEnabled = LocalSettings[EqMath.ENABLED_KEY] as? Boolean ?: store.getBoolean(EqMath.ENABLED_KEY, true),
        )
    }

    companion object {
        const val PREFS_NAME = "player"
        const val SPACE_KEY = "audio.space"
        const val REVERB_KEY = "player.reverb"
        const val HEADROOM_KEY = "audio.eq_headroom"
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
