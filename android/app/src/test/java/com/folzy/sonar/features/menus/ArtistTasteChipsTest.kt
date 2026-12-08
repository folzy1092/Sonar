package com.folzy.sonar.features.menus

import com.folzy.sonar.core.library.ArtistLevel
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** Нажатие на кнопку уровня: то же, что стоит, — снять (`PlaybackEngine.setArtistTaste` iPhone). */
class ArtistTasteChipsTest {
    @Test
    fun `picking another level sets it`() {
        assertEquals(ArtistLevel.More, nextArtistLevel(null, ArtistLevel.More))
        assertEquals(ArtistLevel.Never, nextArtistLevel(ArtistLevel.Less, ArtistLevel.Never))
    }

    @Test
    fun `picking the current level clears it`() {
        assertNull(nextArtistLevel(ArtistLevel.Less, ArtistLevel.Less))
        assertNull(nextArtistLevel(ArtistLevel.Never, ArtistLevel.Never))
    }
}
