package com.folzy.sonar.features.player

import com.folzy.sonar.core.share.SettingsFileV2
import kotlin.test.*
import org.junit.Test

class LyricsAppearanceTest {
    @Test fun defaultsKeepWordTimingAndTheExistingResponsiveSize() {
        val look = LyricsAppearance()
        assertTrue(look.byWord)
        assertFalse(look.copy(mode = "lines").byWord)
        assertEquals(25f, look.font(210f))
        assertEquals(38f, look.font(900f))
        assertEquals(listOf(20f, 25.6f, 32f, 40f),
            LyricsOption.Size.choices.map { look.copy(size = it.first).font(360f) })
        for (d in -7..7) {
            val baseline = LyricsPaneLogic.lineLook(d, true)
            val new = look.line(d, true, true)
            assertEquals(baseline.alpha, new.alpha)
            assertEquals(baseline.blur, new.blur)
            assertEquals(baseline.scale, new.scale)
        }
    }

    @Test fun everyStyleHasItsOwnRenderingAndManualReadingIsStable() {
        fun current(style: String) = LyricsAppearance(style = style).line(0, true, true)
        assertEquals(1f, current("normal").scale)
        assertEquals(1.08f, current("scale").scale)
        assertEquals(14f, current("shift").dx)
        assertEquals(.02f, LyricsAppearance(style = "cinema").spacing)
        assertTrue(LyricsAppearance(style = "blur").line(3, true, true).blur > 0)
        for ((style, _) in LyricsOption.Style.choices) for ((animation, _) in LyricsOption.Animation.choices) {
            val look = LyricsAppearance(style = style, animation = animation)
            assertEquals(LyricTransform(.58f, duration = 0), look.line(1, true, false))
            assertEquals(LyricTransform(LyricsPaneLogic.lineAlpha(1, false), duration = 0), look.line(1, false, true))
        }
    }

    @Test fun animationsAffectTheNextLineAndLadderSkipsJumps() {
        val rows = LyricsOption.Animation.choices.map { LyricsAppearance(animation = it.first).line(1, true, true) }
        assertEquals(10, rows.distinct().size)
        val ladder = LyricsAppearance(animation = "ladder").line(1, true, true)
        assertEquals(0, ladder.ladderStep(15, 1))
        assertEquals(0, ladder.ladderStep(1, 2))
        assertEquals(0, ladder.ladderStep(1, 0))
        assertEquals(3, ladder.ladderStep(4, 3))
    }

    @Test fun profileKeepsAllFourChoicesAndRejectsUnknownValues() {
        for (option in LyricsOption.entries) {
            assertEquals(option.fallback, SettingsFileV2.defaults[option.key])
            assertEquals(option.fallback, option.read("future"))
            for ((value, title) in option.choices) {
                val settings = mapOf<String, Any>(option.key to value)
                assertEquals(settings, SettingsFileV2.decode(SettingsFileV2.encode(settings)))
                assertEquals(title, option.title(value))
            }
            assertNull(SettingsFileV2.decode("""["sonarprefs",2,"android",[["${option.key}","future"]]]"""))
        }
    }
}
