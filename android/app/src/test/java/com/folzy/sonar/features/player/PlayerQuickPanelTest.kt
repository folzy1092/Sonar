package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import org.junit.Test

class PlayerQuickPanelTest {
    @Test fun quickSoundEntryTargetsEqualizerNotSpeedOrBlend() {
        assertEquals(PlayerQuickPanel.Equalizer, PlayerQuickPanel.openSound())
    }

}
