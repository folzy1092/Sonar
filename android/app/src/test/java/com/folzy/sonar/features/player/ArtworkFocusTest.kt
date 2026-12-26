package com.folzy.sonar.features.player

import androidx.compose.ui.unit.dp
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkFocusTest {
    @Test
    fun rotationKeepsArtworkSquareAndMovesButtonsAside() {
        assertEquals(ArtworkFocusLayout(344.dp, false), artworkFocusLayout(360.dp, 720.dp))
        assertEquals(ArtworkFocusLayout(344.dp, true), artworkFocusLayout(720.dp, 360.dp))
        assertEquals(ArtworkFocusLayout(224.dp, false), artworkFocusLayout(320.dp, 320.dp))
        assertEquals(0.dp, artworkFocusLayout(0.dp, 0.dp).side)
    }

    @Test
    fun afterInsetsPauseAndExitFitOutsideTheCover() {
        for (width in listOf(160, 260, 320, 390, 640, 840, 1024)) {
            for (height in listOf(160, 220, 360, 430, 720, 1024, 1280)) {
                val layout = artworkFocusLayout(width.dp, height.dp)
                val longSide = maxOf(width, height).dp
                val shortSide = minOf(width, height).dp
                assertTrue(layout.side + Sp.s4 + Sp.s8 <= longSide)
                assertTrue(Sp.s8 + Sp.s4 + Ctl.l <= shortSide)
                assertTrue(layout.side + Sp.s2 * 2 <= shortSide)
                assertTrue(layout.side > 0.dp)
            }
        }
    }
}
