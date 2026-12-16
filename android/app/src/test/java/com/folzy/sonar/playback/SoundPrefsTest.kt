package com.folzy.sonar.playback

import com.folzy.sonar.playback.fx.EqMath
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

private class MemoryStore(val map: MutableMap<String, Any> = mutableMapOf()) : SoundStore {
    override fun getString(key: String) = map[key] as String?

    override fun getBoolean(key: String, default: Boolean) = map[key] as Boolean? ?: default

    override fun putString(key: String, value: String) {
        map[key] = value
    }

    override fun putBoolean(key: String, value: Boolean) {
        map[key] = value
    }
}

class SoundPrefsTest {
    @Test
    fun emptyStoreGivesDefaults() {
        val state = SoundPrefs(MemoryStore()).state.value
        assertEquals(SoundState(), state)
        assertEquals(0.0, state.semitones)
        assertTrue(state.eqEnabled)
    }

    @Test
    fun pitchLinkedAndEqSurviveRestartButRateDoesNot() {
        val store = MemoryStore()
        val prefs = SoundPrefs(store)
        prefs.setRate(1.25)
        prefs.setPitch(3.0)
        prefs.setPitchLinked(true)
        prefs.setEqGains(EqMath.presets[6].gains)
        prefs.setEqEnabled(false)
        val restored = SoundPrefs(store).state.value
        assertEquals(1.0, restored.rate)
        assertEquals(3.0, restored.pitch)
        assertTrue(restored.pitchLinked)
        assertEquals(EqMath.presets[6].gains, restored.eqGains)
        assertFalse(restored.eqEnabled)
    }

    @Test
    fun keysAreTheOnesOfIos() {
        val store = MemoryStore()
        val prefs = SoundPrefs(store)
        prefs.setPitch(-2.5)
        prefs.setPitchLinked(true)
        prefs.setEqGains(listOf(1.0, 0.5) + List(10) { 0.0 })
        prefs.setEqEnabled(true)
        assertEquals("-2.5", store.map["player.pitch"])
        assertEquals(true, store.map["player.pitch_linked"])
        assertEquals("1,0.5,0,0,0,0,0,0,0,0,0,0", store.map["audio.eq"])
        assertEquals(true, store.map["audio.eq_enabled"])
    }

    @Test
    fun rateAndPitchAreClamped() {
        val prefs = SoundPrefs(MemoryStore())
        prefs.setRate(5.0)
        assertEquals(2.0, prefs.state.value.rate)
        prefs.setPitch(-40.0)
        assertEquals(-12.0, prefs.state.value.pitch)
    }

    @Test
    fun linkedPitchMovesRateAndKeepsOwnPitch() {
        val store = MemoryStore()
        val prefs = SoundPrefs(store)
        prefs.setPitch(2.0)
        prefs.setPitchLinked(true)
        prefs.setPitch(-2.0)
        val state = prefs.state.value
        assertTrue(state.pitchLinked)
        assertEquals(0.89, state.rate)
        assertEquals(2.0, state.pitch)
        assertEquals(SoundMath.linkedSemitones(0.89), state.semitones)
        assertEquals(1.0, SoundPrefs(store).state.value.rate)
        assertEquals(2.0, SoundPrefs(store).state.value.pitch)
    }

    @Test
    fun rateIsNeverWrittenToStore() {
        val store = MemoryStore()
        val prefs = SoundPrefs(store)
        prefs.setRate(1.5)
        prefs.setPitchLinked(true)
        prefs.setPitch(-2.0)
        prefs.resetRate()
        assertFalse(store.map.containsKey("player.rate"))
    }

    @Test
    fun resetRateBringsBackOneAndLinkedPitchFollows() {
        val store = MemoryStore()
        val prefs = SoundPrefs(store)
        prefs.setRate(1.5)
        prefs.setPitchLinked(true)
        assertEquals(SoundMath.linkedSemitones(1.5), prefs.state.value.semitones)
        val saved = store.map.toMap()
        prefs.resetRate()
        assertEquals(1.0, prefs.state.value.rate)
        assertEquals(0.0, prefs.state.value.semitones)
        assertEquals(saved, store.map)
    }

    @Test
    fun resetRateKeepsOwnPitchWhenNotLinked() {
        val prefs = SoundPrefs(MemoryStore())
        prefs.setPitch(3.0)
        prefs.setRate(1.5)
        prefs.resetRate()
        assertEquals(1.0, prefs.state.value.rate)
        assertEquals(3.0, prefs.state.value.semitones)
    }

    @Test
    fun linkedPitchDoesNotTouchStoredPitch() {
        val store = MemoryStore()
        val prefs = SoundPrefs(store)
        prefs.setPitch(2.0)
        prefs.setPitchLinked(true)
        prefs.setPitch(-2.0)
        assertEquals("2.0", store.map["player.pitch"])
    }

    @Test
    fun unlinkingKeepsTheSoundThatWasPlaying() {
        val prefs = SoundPrefs(MemoryStore())
        prefs.setRate(1.5)
        prefs.setPitchLinked(true)
        val heard = prefs.state.value.semitones
        prefs.setPitchLinked(false)
        assertEquals(heard, prefs.state.value.semitones)
        assertEquals(heard, prefs.state.value.pitch)
    }

    @Test
    fun brokenStoredValuesFallBack() {
        val store = MemoryStore(mutableMapOf("player.pitch" to "NaN", "audio.eq" to "1,2,3"))
        val state = SoundPrefs(store).state.value
        assertEquals(1.0, state.rate)
        assertEquals(0.0, state.pitch)
        assertEquals(EqMath.flat, state.eqGains)
    }

    @Test
    fun strayStoredRateIsIgnored() {
        val store = MemoryStore(mutableMapOf("player.rate" to "1.75"))
        assertEquals(1.0, SoundPrefs(store).state.value.rate)
    }

    @Test
    fun eqGainsAreNormalizedTo12Bands() {
        val prefs = SoundPrefs(MemoryStore())
        prefs.setEqGains(listOf(20.0, -20.0))
        val gains = prefs.state.value.eqGains
        assertEquals(12, gains.size)
        assertEquals(12.0, gains[0])
        assertEquals(-12.0, gains[1])
        assertEquals(0.0, gains[2])
    }

    /** После сведения экран видит скорость дека, округлённую до 0.01, а план следующего перехода — точную; в хранилище ничего. */
    @Test
    fun adoptRateShowsRoundedAndKeepsExactWithoutPersisting() {
        val store = MemoryStore()
        val prefs = SoundPrefs(store)
        prefs.adoptRate(0.96774)
        val state = prefs.state.value
        assertEquals(0.97, state.rate)
        assertEquals(0.96774, state.exactRate)
        assertTrue(store.map.isEmpty())
        // выбор человека или новый трек — снова обычная скорость
        prefs.setRate(1.1)
        assertEquals(1.1, prefs.state.value.exactRate)
        prefs.adoptRate(0.9)
        prefs.resetRate()
        assertEquals(1.0, prefs.state.value.exactRate)
    }

    /** Отвязали тон после сведения: он берётся от точной скорости дека, а не от округлённой для экрана. */
    @Test
    fun unlinkingTakesPitchFromExactDeckRate() {
        val prefs = SoundPrefs(MemoryStore())
        prefs.setPitchLinked(true)
        prefs.adoptRate(1.0449)
        // экран: 1.04 → 0.7 пт; точная 1.0449 → 0.8 пт
        prefs.setPitchLinked(false)
        assertEquals(SoundMath.linkedSemitones(1.0449), prefs.state.value.pitch)
        assertEquals(0.8, prefs.state.value.pitch)
    }
}
