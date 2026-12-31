package com.folzy.sonar.core.providers

import org.junit.Assert.*
import org.junit.Test

class CatalogLinkTest {
    @Test fun appleAcceptsPublicCatalogLinksAndStripsCampaigns() {
        val link = CatalogLink.parse("https://music.apple.com/US/playlist/summer/pl.a123?l=en#x")!!
        assertEquals("https://music.apple.com/us/playlist/summer/pl.a123", link.url)
        assertTrue(link.importable)
        assertEquals(link.sourceRef, CatalogLink.parse("https://music.apple.com/us/playlist/otro/pl.a123")!!.sourceRef)
        assertEquals(link.sourceRef, CatalogLink.parse(link.sourceRef)!!.sourceRef)
        assertEquals("album", CatalogLink.parse("https://music.apple.com/us/album/demo/1234")?.kind)
        assertTrue(CatalogLink.parse("https://music.apple.com/us/song/demo/123")!!.importable)
        assertFalse(CatalogLink.parse("https://music.apple.com/us/artist/demo/123")!!.importable)
        for (u in listOf(
            "http://music.apple.com/us/album/demo/1", "https://music.apple.com:443/us/album/demo/1",
            "https://user@music.apple.com/us/album/demo/1", "https://music.apple.com.evil.example/us/album/demo/1",
            "https://music.apple.com/us/album/%2e%2e/123", "https://music.apple.com/us/album/%2f/123",
            "https://music.apple.com/us/album/demo/123?i=",
            "https://music.apple.com/us/playlist/demo/991", "https://music.apple.com/us/album/demo/12/other",
        )) assertNull(u, CatalogLink.parse(u))
    }

    @Test fun selectorPreservesOneSongButNeverImportsTheAlbum() {
        val album = "https://music.apple.com/us/album/demo/123"
        val song = CatalogLink.parse("$album?token=drop&%69=%34")!!
        assertEquals("$album?i=4", song.url)
        assertFalse(song.importable)
        assertEquals("track", song.kind)
        assertTrue(CatalogLink.parse("$album?campaign=x%26i%3D5")!!.importable)
        for (u in listOf("$album?i=2&I=3","$album?i", "$album?i=no", "$album?i=4%265", "https://music.apple.com/us/playlist/list/pl.x?i=1"))
            assertNull(CatalogLink.parse(u))
        assertTrue(CatalogLink.onCatalogHost("https://vk.com/music/playlist/1_2?access_key=private"))
        assertFalse(CatalogLink.onCatalogHost("https://notvk.com/track/1"))
    }

    @Test fun deezerCatalogLinksAreExternalWithNoTracking() {
        val link = CatalogLink.parse("https://deezer.com/en-us/playlist/4162?share=example#test")!!
        assertEquals("https://www.deezer.com/playlist/4162", link.url)
        assertFalse(link.importable)
        assertNull(CatalogLink.parse("https://www.deezer.com/album/9999999999999999999"))
        assertNull(CatalogLink.parse("https://link.deezer.com/s/abc"))
        assertNull(CatalogLink.parse("https://www.deezer.com/track/1/anything"))
    }

    @Test fun vkRecognizesPublicIdsOnlyAndNeverExpandsPrivateLinks() {
        val a = CatalogLink.parse("https://m.vk.com/music?z=audio_playlist-123_42")!!
        assertEquals("https://vk.com/music/playlist/-123_42", a.url)
        assertEquals(a, CatalogLink.parse(a.url))
        assertFalse(a.importable)
        assertEquals("https://vk.com/audio43_12", CatalogLink.parse("https://www.vk.com/music/track/43_12")?.url)
        for (bad in listOf("https://vk.com/music?z=audio_playlist-123_42_key", "https://vk.com/music/album/-1_0",
            "https://vk.com/music/playlist/-1_2?access_key=abc", "https://vk.com/music/playlist/-1_2#key",
            "https://notvk.com/audio2_1", "https://vk.com/audio-9223372036854775808_1",
            "https://vk.com/music?z=audio_playlist-123_42&access_key=")) assertNull(bad, CatalogLink.parse(bad))
    }
}
