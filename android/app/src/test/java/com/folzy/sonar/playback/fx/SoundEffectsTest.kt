package com.folzy.sonar.playback.fx

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.playback.SoundState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

@UnstableApi
class SoundEffectsTest {
    private val model = HeadphoneProfile("123456789abc", "Test", "Local", preamp = -3.0,
        filters = listOf(HeadphoneFilter("PK", 1000.0, 1.0, 3.0)))
    private val rate = 44100

    private fun Equalizer.run(source: FloatArray): FloatArray {
        val input = ByteBuffer.allocateDirect(source.size * 4).order(ByteOrder.nativeOrder())
        for (x in source) input.putFloat(x)
        input.flip()
        queueInput(input)
        assertFalse(input.hasRemaining())
        val result = output.order(ByteOrder.nativeOrder())
        assertEquals(source.size * 4, result.remaining())
        return FloatArray(source.size) { result.float }
    }

    private fun processor(sound: SoundState, channels: Int = 2) = Equalizer().apply {
        configureCurve(sound)
        configure(AudioFormat(rate, channels, C.ENCODING_PCM_FLOAT))
        flush(StreamMetadata.DEFAULT)
    }

    @Test fun spaceContractMatchesAllSteps() {
        val send = listOf(0.0, 0.0, .05, .1, .124, .148, .172, .196, .22, .245, .27, .295, .32, .34, .36, .38, .4)
        for ((i, expected) in send.withIndex()) assertEquals(expected, SpaceParams.of(i).send)
        assertEquals(.7, SpaceParams.of(16).reverb(.5))
        assertEquals(1.25, SpaceParams.of(1).values[3])
        assertEquals(.26, SpaceParams.of(50).values[0])
        assertEquals(SpaceParams.of(0), SpaceParams.of(-1))
    }

    @Test fun reverbTailStaysOnItsChannelAndStopsAtSeek() {
        val source = FloatArray(rate).also { it[0] = .5f }
        val eq = processor(SoundState(reverb = 1.0))
        val out = eq.run(source)
        assertEquals(.3f, out[0], .00001f)
        assertTrue(out.indices.filter { it % 2 == 1 }.all { out[it] == 0f })
        assertTrue(out.drop(2000).any { abs(it) > .001f })
        assertTrue(eq.run(FloatArray(rate)).any { abs(it) > .00001f })
        eq.flush(StreamMetadata.DEFAULT)
        assertTrue(eq.run(FloatArray(rate)).all { it == 0f })
    }

    @Test fun incompleteFinalFrameCannotStallTheSink() {
        val eq = processor(SoundState(space = 8, reverb = .2))
        assertEquals(.25f, eq.run(floatArrayOf(.25f)).single())
    }

    @Test fun spaceNeedsStereoAndAnyUnsupportedPcmGoesThrough() {
        val source = FloatArray(5000) { if (it % 3 == 0) .8f else -.1f }
        for (channels in listOf(1, 6)) {
            val eq = processor(SoundState(space = 16), channels)
            assertEquals(if (channels == 1) 1 else 0, eq.supportedChannels)
            assertTrue(source.contentEquals(eq.run(source)))
            assertEquals(AudioFormat.NOT_SET, eq.configure(AudioFormat(rate, channels, C.ENCODING_PCM_24BIT)))
            assertEquals(0, eq.supportedChannels)
        }
    }

    @Test fun allStepsProduceDistinctPcmAndReturnToExactBypassWithoutStaleTails() {
        val source = FloatArray(rate) { i -> (.12 * sin(2 * PI * (i / 2) * (if (i % 2 == 0) 500 else 720) / rate)).toFloat() }
        val eq = processor(SoundState())
        assertTrue(eq.run(source).contentEquals(source))
        val stages = mutableSetOf<Int>()
        for (i in 1..16) {
            eq.configureCurve(SoundState(space = i))
            val out = eq.run(source)
            assertTrue(stages.add(out.contentHashCode()))
            assertTrue(out.all { it in -1f..1f })
            assertFalse(out.contentEquals(source))
        }
        eq.configureCurve(SoundState())
        repeat(2) { eq.run(source) }
        assertTrue(eq.run(source).contentEquals(source))
    }

    @Test fun profileToggleRemainsContinuousAndIndependentOfEqAndLimiter() {
        val tone = FloatArray(rate) { i -> (.12 * sin(2 * PI * (i / 2) * 500 / rate)).toFloat() }
        val initial = SoundState(eqEnabled = false)
        val eq = processor(initial)
        eq.run(tone)
        eq.configureCurve(initial.copy(headphones = model))
        val out = eq.run(tone)
        assertEquals(tone[0], out[0], .00001f)
        assertTrue(out.drop(2000).max() < .115f)
        eq.configureCurve(initial.copy(headphones = model, headphoneOn = false))
        eq.run(tone)
        assertTrue(eq.run(tone).contentEquals(tone))
        eq.configureCurve(SoundState(headphones = model, eqGains = List(12) { 9.0 }, space = 16, reverb = .8))
        val hot = eq.run(FloatArray(rate) { tone[it] * 8f })
        assertTrue(hot.any { abs(it) == 1f })
        assertTrue(hot.all { it in -1f..1f })
    }
}
