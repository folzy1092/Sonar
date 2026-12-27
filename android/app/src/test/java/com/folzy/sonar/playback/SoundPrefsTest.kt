package com.folzy.sonar.playback

import com.folzy.sonar.playback.fx.EqMath
import com.folzy.sonar.playback.fx.HeadphoneFilter
import com.folzy.sonar.playback.fx.HeadphoneProfile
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
}

class EqProfilesTest {
    private val store = MemoryStore()
    private val prefs = SoundPrefs(store)
    private val profiles = prefs.profiles
    private val shown get() = profiles.state.value
    private val curve = EqMath.presets[1].gains
    private val b = EqMath.presets[4].gains
    private val output = checkNotNull(eqOutput(8, "test-port", "Speaker"))

    @Test
    fun explicitLinkOnlyLocalAndOwnerScoped() {
        profiles.owner("server", "a")
        profiles.route(output)
        prefs.setEqGains(curve)
        profiles.saveDevice(EqDevice.Car, shown)
        val stale = shown
        profiles.route(eqOutput(8, "other-port", "Speaker"))
        profiles.link(EqDevice.Car, stale)
        assertTrue(shown.saved.links.isEmpty())
        profiles.route(output)
        profiles.link(EqDevice.Car, shown)
        prefs.setEqGains(b)
        assertFalse(store.map.toString().contains("test-port"))
        assertEquals(EqMath.encode(curve), store.map[EqMath.GAINS_KEY])
        profiles.owner("server", "b")
        assertTrue(shown.saved.links.isEmpty())
        assertEquals(curve, shown.gains)
        profiles.owner("other", "a")
        assertTrue(shown.saved.profiles.isEmpty())
        val restarted = SoundPrefs(store).profiles
        restarted.owner("server", "a")
        restarted.route(output.copy(label = "renamed"))
        assertEquals(EqLayer.Device, restarted.state.value.layer)
        assertEquals(b, restarted.state.value.gains)
        restarted.unlinkAll(restarted.state.value)
        assertEquals(curve, restarted.state.value.gains)
        assertEquals(b, restarted.state.value.saved.profiles[EqDevice.Car])
        assertEquals(null, eqOutput(8, null, "Speaker"))
        assertEquals(null, eqOutput(8, "02:00:00:00:00:00", "Speaker"))
        assertTrue(eqOutput(2, null, "Speaker") != null)
    }

    @Test
    fun trackOverridesSessionThenDeviceThenGlobalPerDeck() {
        profiles.owner("server", "a")
        profiles.route(output)
        profiles.saveDevice(EqDevice.Speaker, shown)
        prefs.setEqGains(curve)
        profiles.toggleSession(shown)
        prefs.setEqGains(b)
        profiles.playing("sc:1")
        profiles.toggleTrack(shown)
        prefs.setEqGains(EqMath.flat)
        assertEquals(EqLayer.Track, shown.layer)
        assertEquals(EqMath.flat, profiles.forDeck("sc:1"))
        assertEquals(b, profiles.forDeck("sc:2"))
        profiles.toggleTrack(shown)
        assertEquals(b, prefs.state.value.eqGains)
        profiles.toggleSession(shown)
        assertEquals(curve, prefs.state.value.eqGains)
        profiles.playing("sc:2")
        assertEquals(EqMath.flat, profiles.forDeck("sc:1"))
        profiles.useDevice(null, shown)
        assertEquals(EqLayer.Global, shown.layer)
        profiles.playing("sc:1")
        assertEquals(EqLayer.Track, shown.layer)
        assertFalse(store.map.toString().contains("sc:1"))
        profiles.owner("server", "b")
        profiles.playing("sc:1")
        assertEquals(EqLayer.Global, shown.layer)
    }

    @Test
    fun previewSavesOnlyExplicitIntermediateCurveAndNeverChangesPitchOrRate() {
        prefs.setRate(1.2)
        prefs.setPitch(2.0)
        prefs.setEqGains(curve)
        profiles.playing("sc:1")
        val baseline = prefs.state.value
        val disk = store.map.toMap()
        profiles.compare("A", shown)
        val token = checkNotNull(shown.compare).token
        profiles.preview(token) { it.choose(EqChoice("B", b)) }
        assertEquals(b, prefs.state.value.eqGains)
        repeat(500) { n -> profiles.preview(token) { it.copy(percent = n % 101) } }
        assertEquals(disk, store.map)
        profiles.finish(token, false)
        assertEquals(baseline, prefs.state.value)
        profiles.compare("A", shown)
        val new = checkNotNull(shown.compare).token
        profiles.preview(new) { it.choose(EqChoice("B", b)).copy(percent = 50) }
        val blend = curve.indices.map { EqMath.clamp((curve[it] + b[it]) / 2) }
        assertEquals(blend, prefs.state.value.eqGains)
        profiles.finish(token, false)
        profiles.finish(new, true)
        assertEquals(baseline.copy(eqGains = blend), prefs.state.value)
        assertEquals(blend, SoundPrefs(store).state.value.eqGains)
        profiles.compare("A", shown)
        val stale = checkNotNull(shown.compare).token
        profiles.preview(stale) { it.choose(EqChoice("B", EqMath.flat)) }
        profiles.playing("sc:2")
        profiles.finish(stale, true)
        assertEquals(blend, prefs.state.value.eqGains)
    }

    @Test
    fun routeOrAccountChangeEndsComparisonWithoutApplyingThePreview() {
        profiles.owner("server", "a")
        profiles.toggleSession(shown)
        prefs.setEqGains(curve)
        profiles.compare("A", shown)
        val token = checkNotNull(shown.compare).token
        profiles.preview(token) { it.choose(EqChoice("B", b)) }
        profiles.route(output)
        assertEquals(null, shown.compare)
        assertEquals(curve, shown.gains)
        profiles.owner("server", "a")
        assertEquals(null, shown.session)
        assertEquals(EqMath.flat, shown.gains)
    }

    @Test fun sceneAndHeadphonesSurviveRestartAndFreeModeNeverErasesTheSelection() {
        val storage = MemoryStore()
        val profile = HeadphoneProfile("123456789abc", "Test", "Local", preamp = -4.5,
            filters = listOf(HeadphoneFilter("PK", 500.0, .8, 2.0)))
        val prefs = SoundPrefs(storage)
        prefs.setSpace(24)
        prefs.setReverb(.32)
        prefs.setReverb(Double.NaN)
        prefs.setHeadphones(profile)
        val restored = SoundPrefs(storage)
        val saved = restored.state.value
        assertEquals(16, saved.space)
        assertEquals(.32, saved.reverb)
        assertTrue(saved.headphoneOn)
        assertEquals(profile, saved.headphones)
        assertEquals(saved, saved.gated(false))
        assertEquals(saved.copy(space = 0, reverb = 0.0), saved.gated(true))
        assertEquals(2, saved.copy(space = 2).gated(true).space)
        assertEquals(saved, SoundPrefs(storage).state.value)
        restored.setHeadphoneOn(false)
        assertEquals(saved.copy(headphoneOn = false), SoundPrefs(storage).state.value)
        restored.setHeadphones(profile)
        assertEquals(saved, SoundPrefs(storage).state.value)
    }
}
