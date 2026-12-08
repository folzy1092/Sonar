package com.folzy.sonar.features.menus

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class TrackMenuLogicTest {
    private val artist = ArtistRef(ref = "sca:7", name = "Артист")
    private val full = Track(
        ref = "sc:1",
        title = "Трек",
        artist = "Артист",
        artists = listOf(artist),
        album = AlbumRef(ref = "scalb:5", title = "Альбом"),
        url = "https://soundcloud.com/a/t",
    )

    @Test
    fun searchRowHasEverythingExceptRemove() {
        assertEquals(
            listOf(
                TrackMenuAction.Like,
                TrackMenuAction.AddToPlaylist,
                TrackMenuAction.AddToQueue,
                TrackMenuAction.PlayNext,
                TrackMenuAction.GoToArtist,
                TrackMenuAction.GoToAlbum,
                TrackMenuAction.Download,
                TrackMenuAction.Share,
            ),
            TrackMenuLogic.actions(full, canRemove = false),
        )
    }

    @Test
    fun ownPlaylistRowGetsRemoveBeforeShare() {
        val actions = TrackMenuLogic.actions(full, canRemove = true)
        assertEquals(TrackMenuAction.RemoveFromPlaylist, actions[actions.indexOf(TrackMenuAction.Share) - 1])
    }

    @Test
    fun noAlbumNoAlbumItem() {
        val actions = TrackMenuLogic.actions(full.copy(album = null), canRemove = false)
        assertEquals(false, TrackMenuAction.GoToAlbum in actions)
        assertEquals(true, TrackMenuAction.GoToArtist in actions)
    }

    @Test
    fun blankAlbumRefCountsAsNoAlbum() {
        assertNull(TrackMenuLogic.album(full.copy(album = AlbumRef(ref = " ", title = "x"))))
    }

    @Test
    fun soundCloudArtistWithoutIdHasNoPage() {
        val track = full.copy(artists = listOf(ArtistRef(ref = "sca:0", name = "Аноним")))
        assertNull(TrackMenuLogic.artist(track))
        assertEquals(false, TrackMenuAction.GoToArtist in TrackMenuLogic.actions(track, canRemove = false))
    }

    @Test
    fun trackWithoutArtistListHasNoArtistItem() {
        assertEquals(false, TrackMenuAction.GoToArtist in TrackMenuLogic.actions(full.copy(artists = emptyList()), canRemove = false))
    }

    @Test
    fun mainArtistIsFirstOneWithRealPage() {
        val track = full.copy(artists = listOf(ArtistRef("sca:0", "Пустой"), ArtistRef("sca:9", "Настоящий")))
        assertEquals("sca:9", TrackMenuLogic.artist(track)?.ref)
    }

    @Test
    fun likeAndAddToPlaylistAreAlwaysThere() {
        val bare = Track(ref = "sc:2", title = "T", artist = "")
        assertEquals(
            listOf(TrackMenuAction.Like, TrackMenuAction.AddToPlaylist, TrackMenuAction.AddToQueue, TrackMenuAction.PlayNext, TrackMenuAction.Download),
            TrackMenuLogic.actions(bare, canRemove = false),
        )
    }

    @Test
    fun localFileHasNoDownloadItem() {
        val local = Track(ref = "local:1", title = "T", artist = "")
        assertEquals(false, TrackMenuAction.Download in TrackMenuLogic.actions(local, canRemove = false))
    }

    @Test
    fun downloadGoesAfterNavigationAndBeforeRemove() {
        val actions = TrackMenuLogic.actions(full, canRemove = true)
        assertEquals(TrackMenuAction.GoToAlbum, actions[actions.indexOf(TrackMenuAction.Download) - 1])
        assertEquals(TrackMenuAction.RemoveFromPlaylist, actions[actions.indexOf(TrackMenuAction.Download) + 1])
    }

    @Test
    fun queueItemsAreThereForAnyTrackEvenUnavailableOne() {
        val dead = full.copy(available = false, url = null, album = null, artists = emptyList())
        val actions = TrackMenuLogic.actions(dead, canRemove = false)
        assertEquals(true, TrackMenuAction.AddToQueue in actions)
        assertEquals(true, TrackMenuAction.PlayNext in actions)
    }

    @Test
    fun queueItemsGoRightAfterPlaylistAndBeforeNavigation() {
        val actions = TrackMenuLogic.actions(full, canRemove = true)
        assertEquals(
            listOf(TrackMenuAction.AddToPlaylist, TrackMenuAction.AddToQueue, TrackMenuAction.PlayNext, TrackMenuAction.GoToArtist),
            actions.subList(1, 5),
        )
    }

    @Test
    fun shareTextNeedsLink() {
        assertEquals("Артист — Трек\nhttps://soundcloud.com/a/t", TrackMenuLogic.shareText(full))
        assertNull(TrackMenuLogic.shareText(full.copy(url = null)))
        assertNull(TrackMenuLogic.shareText(full.copy(url = "  ")))
    }

    @Test
    fun lineWithoutArtistIsTitleOnly() {
        assertEquals("Трек", TrackMenuLogic.line(full.copy(artist = "")))
    }
}
