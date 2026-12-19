package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

// Скорость и тон дека после сведения (`BlendHoldSound`): после передачи дека — возврат к цели (`BlendRateReturn`),
// временный коэффициент перехода в `SoundPrefs` не принимается. Менять вместе с iPhone `PlaybackEngine.hold(false)`.

class BlendHoldSoundTest {
    private val plain = SoundState()

    /** Дек B после перехода: скорость 1.067, свой тон 0 (множитель 1). */
    private fun promoted(own: SoundState = plain, hold: BlendHoldSound = BlendHoldSound()): BlendHoldSound {
        hold.onHold()
        hold.onNewTrack()
        hold.onPromoted(own)
        return hold
    }

    private fun pitchOf(own: SoundState, speed: Float): Float = SoundMath.playbackParams(speed.toDouble(), own.pitch, own.pitchLinked).second

    @Test
    fun promotedDeckGlidesBackAndApplySoundStaysOut() {
        val hold = promoted()
        val result = hold.release(plain, inRoom = false, deckSpeed = 1.067f, deckPitch = 1f)
        assertEquals(HoldOutcome.GLIDE, result.outcome)
        assertEquals(1.067f.toDouble(), result.speed)
        assertFalse(result.pitchMismatch)
        // звук пользователя не тронут (цель — 1×), а `applySound` не пишет поверх возврата
        assertFalse(hold.shouldWrite(plain))
        assertFalse(hold.shouldWrite(plain))
    }

    @Test
    fun humanChangeDuringReturnWritesAgain() {
        val hold = promoted()
        hold.release(plain, false, 1.067f, 1f)
        assertTrue(hold.shouldWrite(plain.copy(rate = 1.2)))
        // возврат снят: дальше всё пишет `applySound`
        assertTrue(hold.shouldWrite(plain))
    }

    @Test
    fun roomIsNotReturned() {
        val hold = promoted()
        val result = hold.release(plain, inRoom = true, deckSpeed = 1.067f, deckPitch = 1f)
        assertEquals(HoldOutcome.WRITE, result.outcome)
        assertTrue(hold.shouldWrite(plain))
    }

    @Test
    fun humanChangedSpeedOrPitchDuringTransitionIsApplied() {
        val speed = promoted()
        assertEquals(HoldOutcome.WRITE, speed.release(plain.copy(rate = 1.3), false, 1.067f, 1f).outcome)
        assertTrue(speed.shouldWrite(plain.copy(rate = 1.3)))
        val pitch = promoted()
        assertEquals(HoldOutcome.WRITE, pitch.release(plain.copy(pitch = 3.0), false, 1.067f, 1f).outcome)
        assertTrue(pitch.shouldWrite(plain.copy(pitch = 3.0)))
    }

    @Test
    fun newTrackForgetsReturn() {
        val hold = promoted()
        hold.release(plain, false, 1.067f, 1f)
        assertFalse(hold.shouldWrite(plain))
        hold.onNewTrack()
        assertTrue(hold.shouldWrite(plain))
    }

    @Test
    fun cancelBeforePromoteWritesNothingNew() {
        val hold = BlendHoldSound()
        hold.onHold()
        // A играет дальше; промоута не было — возвращать нечего, решает `applySound` (пишет, только если скорость разошлась)
        val result = hold.release(plain, false, 1.0f, 1f)
        assertEquals(HoldOutcome.WRITE, result.outcome)
    }

    @Test
    fun promotedFlagLivesOneHold() {
        val hold = promoted()
        hold.release(plain, false, 1.067f, 1f)
        hold.onHold()
        assertEquals(HoldOutcome.WRITE, hold.release(plain, false, 1.067f, 1f).outcome)
    }

    @Test
    fun ownUnlinkedPitchOnDeckIsReturnedWithoutMismatch() {
        // свой тон +2 пт: дек B получил его ещё тихим — параметры дека совпадают со звуком пользователя
        val own = plain.copy(pitch = 2.0)
        val hold = promoted(own)
        val deckPitch = pitchOf(own, 1.067f)
        assertEquals(deckPitch, SoundMath.pitchRatio(2.0).toFloat())
        val result = hold.release(own, false, 1.067f, deckPitch)
        assertEquals(HoldOutcome.GLIDE, result.outcome)
        assertFalse(result.pitchMismatch)
    }

    @Test
    fun linkedPitchFollowsSpeed() {
        val own = plain.copy(pitchLinked = true)
        val hold = promoted(own)
        val result = hold.release(own, false, 1.067f, 1.067f)
        assertEquals(HoldOutcome.GLIDE, result.outcome)
        assertFalse(result.pitchMismatch)
    }

    /** Дек B с чужим тоном (потерянный свой тон): возврат поправит его вместе со скоростью, в журнал — `pitch_mismatch`. */
    @Test
    fun pitchMismatchIsReportedAndReturned() {
        val own = plain.copy(pitch = 2.0)
        val result = promoted(own).release(own, false, 1.067f, 1f)
        assertEquals(HoldOutcome.GLIDE, result.outcome)
        assertTrue(result.pitchMismatch)
    }

    /** «В темпе трека»: `applySound` сравнивает `effectiveSound` (deckRate цели, тон свой), а не сырой звук пользователя. */
    @Test
    fun fixedTempoReturnIsNotDroppedByEffectiveSound() {
        val effective = plain.copy(deckRate = 1.2, pitchLinked = false)
        val hold = promoted(plain)
        val result = hold.release(plain, false, 1.05f, 1f, effective)
        assertEquals(HoldOutcome.GLIDE, result.outcome)
        // `applySound` под возвратом приходит с effectiveSound — возврат держится, а не снимается на первой же записи
        assertFalse(hold.shouldWrite(effective))
        assertFalse(hold.shouldWrite(effective))
        // сырой звук без deckRate — уже другой звук: человек сменил режим, возврат снимается
        assertTrue(hold.shouldWrite(plain))
    }

    @Test
    fun onlyExplicitFixedTempoExitImmediatelyRestoresUserRate() {
        for (rate in listOf(1.05f, 0.97f, 0.93f)) {
            val fixed = plain.copy(deckRate = 1.2)
            assertEquals(HoldOutcome.GLIDE, promoted().release(plain, false, rate, 1f, fixed, explicitTempoExit = false).outcome)
            val exit = promoted()
            assertEquals(HoldOutcome.WRITE, exit.release(plain, false, rate, 1f, plain, explicitTempoExit = true).outcome)
            assertTrue(exit.shouldWrite(plain))
        }
    }

    @Test
    fun humanChangeDuringFixedTempoReturnStillWrites() {
        val effective = plain.copy(deckRate = 1.2)
        val hold = promoted(plain)
        hold.release(plain, false, 1.05f, 1f, effective)
        assertTrue(hold.shouldWrite(effective.copy(pitch = 3.0)))
    }
}
