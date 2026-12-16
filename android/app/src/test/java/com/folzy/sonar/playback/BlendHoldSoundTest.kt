package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

// Скорость и тон дека после сведения (`BlendHoldSound`) — порт `PlaybackEngine.hold(false)` с iPhone; менять в обоих местах.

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
    fun adoptsDeckSpeedAfterPromoteAndStopsWriting() {
        val hold = promoted()
        val result = hold.release(plain, inRoom = false, deckSpeed = 1.067f, deckPitch = 1f, deckPlaying = true)
        assertEquals(HoldOutcome.ADOPTED, result.outcome)
        assertEquals(1.067f.toDouble(), result.speed)
        // состояние после `adoptRate`: экран видит 1.07, точная скорость в `deckRate`
        val adopted = plain.copy(rate = SoundMath.clampRate(result.speed), deckRate = result.speed)
        assertFalse(hold.shouldWrite(adopted))
        assertFalse(hold.shouldWrite(adopted))
    }

    @Test
    fun humanChangeAfterAdoptWritesAgainAndForgetsAccepted() {
        val hold = promoted()
        val result = hold.release(plain, false, 1.067f, 1f, true)
        val adopted = plain.copy(rate = SoundMath.clampRate(result.speed), deckRate = result.speed)
        assertTrue(hold.shouldWrite(adopted.copy(rate = 1.2, deckRate = null)))
        // принятое снято: возврат к прежнему состоянию уже пишется
        assertTrue(hold.shouldWrite(adopted))
    }

    @Test
    fun roomIsNotAdopted() {
        val hold = promoted()
        val result = hold.release(plain, inRoom = true, deckSpeed = 1.067f, deckPitch = 1f, deckPlaying = true)
        assertEquals(HoldOutcome.WRITE, result.outcome)
        assertTrue(hold.shouldWrite(plain))
    }

    @Test
    fun humanChangedSpeedOrPitchDuringTransitionIsApplied() {
        val speed = promoted()
        assertEquals(HoldOutcome.WRITE, speed.release(plain.copy(rate = 1.3), false, 1.067f, 1f, true).outcome)
        assertTrue(speed.shouldWrite(plain.copy(rate = 1.3)))
        val pitch = promoted()
        assertEquals(HoldOutcome.WRITE, pitch.release(plain.copy(pitch = 3.0), false, 1.067f, 1f, true).outcome)
        assertTrue(pitch.shouldWrite(plain.copy(pitch = 3.0)))
    }

    @Test
    fun newTrackForgetsAcceptedSpeed() {
        val hold = promoted()
        val result = hold.release(plain, false, 1.067f, 1f, true)
        val adopted = plain.copy(rate = SoundMath.clampRate(result.speed), deckRate = result.speed)
        assertFalse(hold.shouldWrite(adopted))
        hold.onNewTrack()
        assertTrue(hold.shouldWrite(adopted))
    }

    @Test
    fun cancelBeforePromoteWritesNothingNew() {
        val hold = BlendHoldSound()
        hold.onHold()
        // A играет дальше; промоута не было — принимать нечего, решает `applySound` (пишет, только если скорость разошлась)
        val result = hold.release(plain, false, 1.0f, 1f, true)
        assertEquals(HoldOutcome.WRITE, result.outcome)
    }

    @Test
    fun promotedFlagLivesOneHold() {
        val hold = promoted()
        hold.release(plain, false, 1.067f, 1f, true)
        hold.onHold()
        assertEquals(HoldOutcome.WRITE, hold.release(plain, false, 1.067f, 1f, true).outcome)
    }

    @Test
    fun ownUnlinkedPitchOnDeckIsAdopted() {
        // свой тон +2 пт: дек B получил его ещё тихим — параметры дека совпадают со звуком пользователя
        val own = plain.copy(pitch = 2.0)
        val hold = promoted(own)
        val deckPitch = pitchOf(own, 1.067f)
        assertEquals(deckPitch, SoundMath.pitchRatio(2.0).toFloat())
        assertEquals(HoldOutcome.ADOPTED, hold.release(own, false, 1.067f, deckPitch, true).outcome)
    }

    @Test
    fun linkedPitchFollowsSpeedAndIsAdopted() {
        val own = plain.copy(pitchLinked = true)
        val hold = promoted(own)
        assertEquals(HoldOutcome.ADOPTED, hold.release(own, false, 1.067f, 1.067f, true).outcome)
    }

    /** Дек B с чужим тоном (потерянный свой тон): на играющем не пишем и сообщаем, на неиграющем — записываем. */
    @Test
    fun pitchMismatchIsNotWrittenToPlayingDeck() {
        val own = plain.copy(pitch = 2.0)
        val playing = promoted(own)
        val result = playing.release(own, false, 1.067f, 1f, deckPlaying = true)
        assertEquals(HoldOutcome.MISMATCH_PLAYING, result.outcome)
        // писать на играющий дек нечем — до следующей смены звука человеком
        assertFalse(playing.shouldWrite(own))
        assertTrue(playing.shouldWrite(own.copy(pitch = 3.0)))

        val idle = promoted(own)
        assertEquals(HoldOutcome.WRITE, idle.release(own, false, 1.067f, 1f, deckPlaying = false).outcome)
        assertTrue(idle.shouldWrite(own))
    }
}
