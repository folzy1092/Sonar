package com.folzy.sonar.playback.fx

import com.folzy.sonar.playback.SoundState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class EqMonitorTest {
    @Test fun quietAudioDoesNotSelectDryAndNewComparisonDoesNotInheritLevels() {
        val monitor = EqMonitor(48000, 2)
        val token = EqAudition()
        monitor.begin(1f, token)
        repeat(48000) {
            monitor.sample(0f, 0f, 0)
            monitor.sample(0f, 0f, 1)
        }
        monitor.begin(1f, token)
        assertFalse(token.ready)
        repeat(48000) {
            val s = if (it % 2 == 0) .02f else -.02f
            monitor.sample(s, s * 2, 0)
            monitor.sample(s, s * 2, 1)
        }
        monitor.begin(1f, token)
        assertTrue(token.ready)
        monitor.reset()
        assertTrue(token.ended)
        val fresh = EqAudition()
        monitor.begin(1f, fresh)
        assertFalse(fresh.ready)
    }

    @Test fun matchingAttenuatesLouderSideAtBothRatesAndRampsWithoutChannelShift() {
        for (rate in listOf(44100, 48000)) for (multiplier in listOf(0.25f, 2f, 4f)) for (gain in listOf(1f, .4f)) {
            val monitor = EqMonitor(rate, 2)
            val token = EqAudition()
            monitor.begin(gain, token)
            val measured = (rate * .64).toInt()
            fun frame(i: Int): Float {
                val x = (.04 * sin(2 * PI * i * 440 / rate)).toFloat()
                val y = monitor.sample(x, x * multiplier, 0)
                val r = monitor.sample(x, x * multiplier, 1)
                if (r != y) error("channels differ")
                return y
            }
            repeat(measured - 1) { frame(it) }
            monitor.begin(gain, token)
            assertFalse(token.ready)
            frame(measured - 1)
            monitor.begin(gain, token)
            assertTrue(token.ready)
            val powers = listOf(false, true, false).map { dry ->
                token.dry = dry
                monitor.begin(gain, token)
                var power = 0.0
                repeat(rate / 2) {
                    val y = frame(it).toDouble()
                    if (it >= rate / 4) power += y * y
                }
                sqrt(power * 8 / rate)
            }
            val expected = .04 * minOf(1f, multiplier * gain)
            powers.forEach { assertEquals(expected, it, .0001) }
            token.dry = true
            monitor.begin(gain, token)
            val before = monitor.sample(.04f, .04f * multiplier, 0)
            token.ended = true
            monitor.begin(gain, token)
            val after = monitor.sample(.04f, .04f * multiplier, 0)
            assertTrue(abs(after - before) < .0005f)
            repeat(rate / 4) { monitor.sample(.04f, .04f * multiplier, 0) }
            monitor.end()
            assertEquals(.04f * multiplier * gain, monitor.sample(.04f, .04f * multiplier, 0), .0001f)
        }
    }

    @Test fun headroomOnlyWhenRequestedAndNoNormalization() {
        val raw = SoundState(eqGains = List(12) { 12.0 })
        assertFalse(raw.compensateEq)
        val checked = raw.copy(eqHeadroom = true)
        assertTrue(checked.compensateEq)
        assertFalse(checked.copy(normalized = true).compensateEq)
        assertFalse(checked.copy(eqEnabled = false).compensateEq)
        assertTrue(checked.copy(normalized = true).eqHeadroom)
        assertEquals(raw.eqGains, checked.eqGains)
    }
}
