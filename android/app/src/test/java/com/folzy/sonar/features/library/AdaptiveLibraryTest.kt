package com.folzy.sonar.features.library

import com.folzy.sonar.core.smart.SmartRules
import com.folzy.sonar.features.player.PlayerBackdropKind
import com.folzy.sonar.features.player.playerBackdrop
import com.folzy.sonar.features.player.splitPlayer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class AdaptiveLibraryTest {
    @Test
    fun narrowPanePhoneLandscapeAndTabletDependOnContentWidth() {
        assertEquals(listOf(1, 2, 3, 4, 6), listOf(238f, 352f, 600f, 788f, 1280f).map(::libraryColumns))
        assertFalse(splitPlayer(392f, 840f))
        assertFalse(splitPlayer(440f, 320f))
        assertTrue(splitPlayer(690f, 336f))
        assertTrue(splitPlayer(768f, 1024f))
        assertTrue(splitPlayer(960f, 1080f))
    }

    @Test
    fun artworkNeverSitsUnderTheTitleOfTheOtherColumn() {
        // Android 37.2, 780 × 360 dp за вычетом панелей, и вертикальный планшет.
        for ((width, height) in listOf(732f to 336f, 768f to 1024f)) {
            for (grid in listOf(false, true)) {
                assertEquals(PlayerBackdropKind.Gradient, playerBackdrop(splitPlayer(width, height), grid, false))
            }
        }
        assertEquals(PlayerBackdropKind.Artwork, playerBackdrop(splitPlayer(360f, 732f), false, false))
        assertEquals(PlayerBackdropKind.Gradient, playerBackdrop(false, false, true))
        assertEquals(PlayerBackdropKind.Gradient, playerBackdrop(false, true, false))
    }

    @Test
    fun editorRoundTripPreservesUnsavedValuesAndTheTarget() {
        val edit = SmartDraft("id", "Новая строка ", SmartRules.blank.copy(limit = 37))
        for (draft in listOf(SmartDraft.blank, edit)) assertEquals(draft, SmartDraft.decode(SmartDraft.encode(draft)))
        assertNull(SmartDraft.decode(listOf("old", "failed", "{")))
    }
}
