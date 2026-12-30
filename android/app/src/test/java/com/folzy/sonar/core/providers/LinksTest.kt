package com.folzy.sonar.core.providers

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Разбор ссылок из строки поиска — те же правила, что `links.rs` на ПК и `Links.swift` на iPhone. */
class LinksTest {
    private fun ref(text: String) = (ServiceLink.parse(text) as? ServiceLink.Ref)?.ref

    @Test
    fun yandexLinks() {
        assertEquals("ym:7", ref("https://music.yandex.ru/album/5/track/7"))
        assertEquals("ym:7", ref("https://music.yandex.ru/track/7?utm=x"))
        assertEquals("ymalb:5", ref("music.yandex.ru/album/5"))
        assertEquals("yma:9", ref("https://music.yandex.com/artist/9"))
        assertEquals("ympl:folzy:1003", ref("https://music.yandex.ru/users/folzy/playlists/1003"))
        assertNull(ServiceLink.parse("https://music.yandex.ru/album/abc"))
    }

    @Test
    fun spotifyLinksAndUris() {
        val id = "4cOdK2wGLETKBW3PvgPWqT"
        assertEquals("sp:$id", ref("https://open.spotify.com/track/$id?si=1"))
        assertEquals("sp:$id", ref("https://open.spotify.com/intl-de/track/$id"))
        assertEquals("spalb:$id", ref("spotify:album:$id"))
        assertEquals("sppl:likes", ref("https://open.spotify.com/collection/tracks"))
        assertNull(ServiceLink.parse("https://open.spotify.com/track/short"))
    }

    @Test
    fun youtubeLinks() {
        assertEquals("yt:dQw4w9WgXcQ", ref("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals("yt:dQw4w9WgXcQ", ref("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=RDabc"))
        assertEquals("ytpl:PL123", ref("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123"))
        assertEquals("ytpl:likes", ref("https://music.youtube.com/playlist?list=LM"))
        assertEquals("ytpl:PL9", ref("https://music.youtube.com/browse/VLPL9"))
        assertEquals("ytalb:MPREb_x", ref("https://music.youtube.com/browse/MPREb_x"))
        assertEquals("yta:UCabc", ref("https://music.youtube.com/channel/UCabc"))
    }

    @Test
    fun soundCloudAndAppleAreKeptAsUrls() {
        assertEquals(
            ServiceLink.SoundCloudUrl("https://soundcloud.com/artist/track"),
            ServiceLink.parse("https://soundcloud.com/artist/track?si=abc#t=1"),
        )
        assertNull(ServiceLink.parse("https://soundcloud.com/"))
        assertEquals(
            ServiceLink.Catalog(CatalogLink(CatalogBrand.Apple, "playlist", "https://music.apple.com/ru/playlist/name/pl.123")),
            ServiceLink.parse("https://music.apple.com/ru/playlist/name/pl.123?l=en"),
        )
        assertNull(ServiceLink.parse("https://music.apple.com/ru/artist/x"))
    }

    @Test
    fun notALink() {
        assertNull(ServiceLink.parse(""))
        assertNull(ServiceLink.parse("два слова"))
        assertNull(ServiceLink.parse("https://example.com/a"))
        assertFalse(ServiceLink.looksLikeLink("radiohead creep"))
        assertTrue(ServiceLink.looksLikeLink("soundcloud.com/a/b"))
        assertTrue(ServiceLink.looksLikeLink("https://example.com"))
    }

    @Test
    fun shortSoundCloudLinks() {
        assertTrue(ServiceLink.isShortSoundCloud("https://on.soundcloud.com/AbC"))
        assertFalse(ServiceLink.isShortSoundCloud("https://soundcloud.com/a/b"))
        assertEquals("https://soundcloud.com/a/b", ServiceLink.expandedSoundCloud("https://soundcloud.com/a/b?ref=x"))
        assertNull(ServiceLink.expandedSoundCloud("https://on.soundcloud.com/AbC"))
        assertNull(ServiceLink.expandedSoundCloud("https://soundcloud.com/"))
        assertNull(ServiceLink.expandedSoundCloud("https://example.com/a"))
    }
}
