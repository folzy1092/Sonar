package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendFixtures
import com.folzy.sonar.core.blend.BlendKind
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import org.junit.Test

class TransitionClipTest {
    private val a = BlendFixtures.track("a")
    private val b = BlendFixtures.track("b")
    private val rate = TransitionClip.RATE

    @Test fun aacFrameAfterSeekCanStartPastTheRequestedSample() {
        val clip = TransitionClip(BlendFixtures.planOf(BlendKind.BASS), a, b)
        val result = FloatArray(2 * clip.frames)
        val left = clip.Deck(true, result)
        val rate = 48000
        // На API 34 первый блок 1024 кадров AAC был пропущен кодеком после seek.
        val late = left.startMs - 16 + 1024 * 1000.0 / rate
        assertFails { left.append(FloatArray(2048), rate, late) }
        val actual = clip.Deck(true, result)
        val early = actual.decodeFromUs / 1000.0 - 16 + 1024 * 1000.0 / rate
        assertTrue(early >= 0 && early < actual.startMs)
        actual.append(FloatArray(2048) { 0.3f }, rate, early)
        assertEquals(0f, result.first())
        assertEquals(0L, clip.Deck(false, result).decodeFromUs)
    }

    @Test fun independentStereoBeforeAndAfterTheHandoff() {
        val plan = BlendFixtures.planOf(BlendKind.BASS)
        val clip = TransitionClip(plan, a, b)
        assertEquals(42 * rate, clip.frames)
        assertEquals(12 * rate, clip.cue)
        val result = FloatArray(2 * clip.frames)
        for (side in 0..1) {
            val deck = clip.Deck(side == 0, result)
            assertEquals(if (side == 0) 48000.0 else 0.0, deck.startMs)
            val buffer = FloatArray(2 * 1024)
            var i = 0
            while (i < 32 * rate) {
                buffer.fill(0f)
                for (j in 0 until 1024) buffer[2*j+side] = .2f * sin((i+j)*.12).toFloat()
                if (deck.append(buffer, rate, deck.startMs + 1000.0 * i / rate)) break
                i += 1024
            }
            deck.finish()
        }
        clip.finish(result)
        fun peak(sec: Int, side: Int) = (sec*rate until (sec+1)*rate).maxOf { abs(result[2*it+side]) }
        assertTrue(peak(10,0) > .15 && peak(10,1) == 0f)
        assertTrue(peak(40,1) > .15 && peak(40,0) == 0f)
        assertEquals(0f, result.first())
        assertEquals(0f, abs(result.last()))
    }

    @Test fun comparisonUsesOneClockAndOneMatchedStereoOutput() {
        val left = FloatArray(19200) { if (it % 2 == 0) .2f else 0f }
        val right = FloatArray(19200) { if (it % 2 == 0) 0f else .7f }
        val pair = ClipComparison(left, right)
        val block = FloatArray(192)
        var read = 0
        repeat(100) { n ->
            pair.selected.set(if (n in 1..10) 1 else n % 2)
            read += pair.read(block)
            for (i in block.indices step 2) {
                val total = block[i] + block[i+1]
                if (n < 98) assertEquals(.2f, total, .000001f)
                if (n == 8) assertEquals(.2f, block[i+1], .000001f)
            }
        }
        assertEquals(19200, read)
        assertEquals(0, pair.read(block))
        val longer = ClipComparison(left, right.copyOf(960))
        var total = 0
        repeat(100) { total += longer.read(block) }
        assertEquals(left.size, total)
        longer.selected.set(1)
        assertEquals(0, longer.read(block))
        assertFails { ClipComparison(left, FloatArray(128)) }
    }

    @Test fun rejectsShortFilesAndTruncatedReads() {
        val plan = BlendFixtures.planOf(BlendKind.DROP)
        assertFails { TransitionClip(plan.copy(outMs = 1000.0), a, b) }
        val clip = TransitionClip(plan, a, b)
        // У Drop после входа B ещё два такта автоматизации до 15-секундного хвоста.
        assertEquals((19.5 * rate).toInt(), clip.cue)
        assertEquals((38.25 * rate).toInt(), clip.frames)
        assertFails { clip.Deck(false, FloatArray(clip.frames * 2)).finish() }
    }
}
