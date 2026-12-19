package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import org.junit.Test

class PlayerQuickPanelTest {
    @Test fun quickSoundEntryTargetsEqualizerNotSpeedOrBlend() {
        assertEquals(PlayerQuickPanel.Equalizer, PlayerQuickPanel.openSound())
    }

    @Test fun disablingBlendDropsAnOpenBlendWithoutResurrectingItOnUnlock() {
        val visible = PlayerQuickPanel.Blend.available(blendOff = true)
        assertEquals(PlayerQuickPanel.Equalizer, visible)
        assertEquals(PlayerQuickPanel.Equalizer, visible.available(blendOff = false))
    }

    @Test fun remoteGateDoesNotBlockSoundSpeedOrTheDismissAction() {
        for (independent in listOf(PlayerQuickPanel.Equalizer, PlayerQuickPanel.Speed, PlayerQuickPanel.Closed)) {
            assertEquals(independent, independent.available(blendOff = true))
        }
        assertEquals(PlayerQuickPanel.Blend, PlayerQuickPanel.Blend.available(blendOff = false))
    }
}
