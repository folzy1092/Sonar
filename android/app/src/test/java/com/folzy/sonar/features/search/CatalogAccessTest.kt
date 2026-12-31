package com.folzy.sonar.features.search

import com.folzy.sonar.core.providers.CatalogBrand
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatalogAccessTest {
    @Test fun itunesMetadataIsIndependentFromApplePlaylistImport() {
        val access = CatalogAccess(mapOf("apple" to CatalogProviderAccess(itunes = true)))
        assertTrue(access.canSearch(CatalogBrand.Apple))
        assertTrue(access.canImport(CatalogBrand.Apple, CatalogKind.Track))
        assertTrue(access.canImport(CatalogBrand.Apple, CatalogKind.Album))
        assertFalse(access.canImport(CatalogBrand.Apple, CatalogKind.Playlist))
        assertFalse(access.canImport(CatalogBrand.Apple, CatalogKind.Artist))
        assertEquals(listOf(CatalogKind.Track, CatalogKind.Album, CatalogKind.Artist), catalogKinds(CatalogBrand.Apple))
    }

    @Test fun approvalAndCanonicalLinksNeverCreatePlaybackSources() {
        val unavailable = CatalogAccess()
        assertFalse(unavailable.canSearch(CatalogBrand.Deezer))
        assertFalse(unavailable.canImport(CatalogBrand.Deezer, CatalogKind.Track))
        val approved = CatalogAccess(mapOf("deezer" to CatalogProviderAccess(search = true, playlistImport = true),
            "vk" to CatalogProviderAccess(search = true, playlistImport = true, playback = true)))
        assertTrue(approved.canSearch(CatalogBrand.Deezer))
        assertTrue(approved.canImport(CatalogBrand.Deezer, CatalogKind.Playlist))
        assertFalse(approved.canSearch(CatalogBrand.VK))
        assertFalse(approved.canImport(CatalogBrand.VK, CatalogKind.Track))
        assertEquals("https://music.apple.com/us/song/-/42", catalogResultLink(CatalogBrand.Apple, CatalogKind.Track, "42", "us")?.url)
        assertEquals("https://www.deezer.com/playlist/42", catalogResultLink(CatalogBrand.Deezer, CatalogKind.Playlist, "42", "us")?.url)
        assertNull(catalogResultLink(CatalogBrand.Apple, CatalogKind.Track, "42?token=bad", "us"))
        assertNull(catalogResultLink(CatalogBrand.Deezer, CatalogKind.Album, "42", "us/"))
        assertNull(catalogResultLink(CatalogBrand.VK, CatalogKind.Track, "42", "us"))
    }
}
