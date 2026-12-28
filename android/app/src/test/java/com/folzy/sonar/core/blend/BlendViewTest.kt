package com.folzy.sonar.core.blend

import java.util.Locale
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlendViewTest {
    private val aMinor = 21

    @Test
    fun analysisLine() {
        val a = BlendFixtures.track("a", key = aMinor).copy(loudness = -9.84)
        fun two(x: Double) = String.format(Locale.US, "%.2f", x)
        assertEquals("128.0 BPM · ${two(a.bpmConf)} · 8A · ${two(a.keyConf)} · −9.8 LUFS", BlendView.analysisLine(a))
        assertTrue(BlendView.analysisLine(a.copy(key = null)).contains(" · — · "))
    }

    @Test
    fun minusSign() {
        assertEquals("−9.8", BlendView.minus(-9.84, 1))
        assertEquals("0.0", BlendView.minus(-0.01, 1))
        assertEquals("3", BlendView.minus(3.0))
    }

    @Test
    fun phaseText() {
        assertEquals("Отладка::идёт", BlendView.phaseText(BlendPhase.RUNNING))
        assertEquals("Отладка::кроссфейд", BlendView.phaseText(BlendPhase.FALLBACK))
    }
}
