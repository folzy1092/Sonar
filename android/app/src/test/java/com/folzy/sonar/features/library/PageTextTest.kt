package com.folzy.sonar.features.library

import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import org.junit.Test
import kotlin.test.assertEquals

class PageTextTest {
    private val plain: (String) -> String = { it }
    private val nbsp = " "

    @Test
    fun `artist stats list listeners and followers`() {
        val artist = Artist(ref = "yma:1", name = "A", followers = 109_300, listeners = 71_600)

        val text = PageText.artistStats(artist, "Яндекс Музыка", Lang.Ru, plain)

        assertEquals("71,6${nbsp}тыс. слушателей · 109,3${nbsp}тыс. подписчиков", text)
    }

    @Test
    fun `artist stats skip what the service does not tell`() {
        val artist = Artist(ref = "sca:1", name = "A", followers = 1)

        assertEquals("1 подписчик", PageText.artistStats(artist, "SoundCloud", Lang.Ru, plain))
    }

    @Test
    fun `artist stats fall back to the service name`() {
        assertEquals("SoundCloud", PageText.artistStats(null, "SoundCloud", Lang.Ru, plain))
        assertEquals("SoundCloud", PageText.artistStats(Artist("sca:1", "A", followers = 0), "SoundCloud", Lang.Ru, plain))
    }

    @Test
    fun `tracks count uses the plural form`() {
        assertEquals("1 трек", PageText.tracks(1, Lang.Ru, plain))
        assertEquals("3 трека", PageText.tracks(3, Lang.Ru, plain))
        assertEquals("12 треков", PageText.tracks(12, Lang.Ru, plain))
    }

    @Test
    fun `album subtitle joins artist year and tracks`() {
        val album = Album(ref = "yma:9", title = "T", artist = "Radiohead", year = 1997)

        assertEquals("Radiohead · 1997 · 12 треков", PageText.albumSubtitle(album, 12, Lang.Ru, plain))
        assertEquals("Radiohead · 1997", PageText.albumSubtitle(album, 0, Lang.Ru, plain))
        assertEquals("", PageText.albumSubtitle(null, 5, Lang.Ru, plain))
    }
}
