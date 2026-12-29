package com.folzy.sonar.features.player

import com.folzy.sonar.core.lyrics.LyricsRuleSet
import com.folzy.sonar.core.lyrics.ReuploadDisplay
import com.folzy.sonar.core.share.SettingsFileV2
import com.folzy.sonar.core.text.TitlePair
import com.folzy.sonar.features.settings.SettingsEntry
import com.folzy.sonar.ui.theme.MobileLook
import com.folzy.sonar.ui.theme.MobileLookState
import org.junit.Assert.*
import org.junit.Test

class PlayerLookTest {
    @Test fun defaultsMatchIPhoneAndLocalOverridesWin() {
        val defaults = MobileLookState()
        assertTrue(defaults.flag(MobileLook.TRACK_COLOR))
        assertFalse(defaults.flag(MobileLook.ADAPT))
        assertEquals("duo", defaults.text(MobileLook.TINT))
        assertEquals(0, defaults.number(MobileLook.DIM))
        assertEquals(0, defaults.number(MobileLook.BLUR))
        assertEquals("standard", defaults.text(MobileLook.PLAYER_STYLE))
        assertEquals("cover_blur", defaults.text(MobileLook.PLAYER_BG))
        assertEquals("left", defaults.text(MobileLook.ALIGN))
        assertEquals("circle", defaults.text(MobileLook.PLAY))
        assertEquals("normal", defaults.text(MobileLook.SLIDER))
        assertTrue(defaults.flag(MobileLook.AVATARS))
        assertTrue(defaults.flag(MobileLook.REUPLOAD))
        val edited = MobileLookState(mapOf(MobileLook.TRACK_COLOR to false, MobileLook.DIM to 60, MobileLook.BLUR to 16))
        assertFalse(edited.flag(MobileLook.TRACK_COLOR))
        assertEquals(60, edited.number(MobileLook.DIM))
        assertEquals(16, edited.number(MobileLook.BLUR))
    }

    @Test fun nativeProfilesPreserveIndependentChoicesAfterReload() {
        val snapshot = mapOf(MobileLook.PLAYER_STYLE to "vinyl", MobileLook.PLAYER_BG to "none",
            MobileLook.ALIGN to "right", MobileLook.PLAY to "square", MobileLook.SLIDER to "wave_bars",
            MobileLook.REUPLOAD to false, MobileLook.AVATARS to true, MobileLook.TAB to "rounded")
        val restored = SettingsFileV2.decode(SettingsFileV2.encode(snapshot))
        assertEquals(snapshot, restored)
        assertNull(SettingsFileV2.decode(SettingsFileV2.encode(snapshot).replace("vinyl", "unknown")))
        val merged = MobileLook.overlay(snapshot, mapOf(MobileLook.PLAY to "clean"))
        assertEquals("clean", merged[MobileLook.PLAY])
        assertEquals("vinyl", merged[MobileLook.PLAYER_STYLE])
        assertEquals(MobileLook.mini(emptyMap()), MobileLook.mini(merged))
    }

    @Test fun styleBarsRemainStableAcrossFramesAndDifferByTrack() {
        val first = decorativeBars("sc:1")
        assertEquals(48, first.size)
        assertTrue(first.all { it in .3f..1f })
        assertArrayEquals(first, decorativeBars("sc:1"), 0f)
        assertFalse(first.contentEquals(decorativeBars("yt:2")))
    }

    @Test fun authorsManualLabelsAndRemixNamesFollowThePlaybackRules() {
        val rules = LyricsRuleSet.parse("""{"authors":["Album artist"],"pairs":{
            "sc:1":{"display":true,"artist":"Singer","title":"Song"},
            "sc:2":{"display":false,"artist":"Other","title":"Other"},
            "ym:1":{"display":true,"artist":"Other","title":"Other"}
        }}""")!!
        assertEquals(TitlePair("Singer", "Song"), ReuploadDisplay.title(rules, "sc:1", "Album artist", "Label"))
        assertNull(ReuploadDisplay.title(rules, "sc:2", "Album artist", "Singer - Song"))
        assertNull(ReuploadDisplay.title(rules, "ym:1", "Uploader", "Singer - Song"))
        assertNull(ReuploadDisplay.title(rules, "yt:1", "Singer", "Singer - Song"))
        assertEquals(TitlePair("Singer", "Song (Live)"),
            ReuploadDisplay.title(rules, "yt:2", "Uploader", "Singer - Song (Live)"))
    }

    @Test fun playerSearchOpensTheCorrectSection() {
        for ((term, index) in mapOf("Пластинка" to 1, "Стекло" to 2, "Выравнивание" to 3,
            "Тонкий" to 4, "Квадрат" to 5, "перезаливов" to 6)) {
            val result = SettingsEntry.search(term, { it }).first { it.pane == SettingsEntry.PlayerView }
            assertEquals(term, index, result.section)
        }
    }
}
