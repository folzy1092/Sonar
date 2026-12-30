package com.folzy.sonar.features.menus

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.share.ShareLinkKind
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
    fun manualSourceOnlyForAccessibleServiceRecordings() {
        for (ref in listOf("sc:1", "ym:2", "sp:abc", "yt:xyz")) {
            assertEquals(true, TrackMenuLogic.canSelectSource(full.copy(ref = ref), emptySet()), ref)
        }
        for (ref in listOf("local:42", "unknown:1", "vk:1", "sc:", "sca:5", "scalb:1")) {
            assertEquals(false, TrackMenuLogic.canSelectSource(full.copy(ref = ref), emptySet()), ref)
        }
        assertEquals(false, TrackMenuLogic.canSelectSource(full.copy(available = false), emptySet()))
        assertEquals(false, TrackMenuLogic.canSelectSource(full, setOf(full.ref)))
    }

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
                TrackMenuAction.FindVersions,
                TrackMenuAction.Download,
                TrackMenuAction.Share,
                TrackMenuAction.CopyLink,
            ),
            TrackMenuLogic.actions(full, canRemove = false),
        )
    }

    @Test
    fun qualityIsBetweenPlayNextAndTheExistingTempoActionInFullPlayer() {
        val actions = TrackMenuLogic.actions(full, canRemove = false, audioQuality = true, tempo = true)
        val playNext = actions.indexOf(TrackMenuAction.PlayNext)
        assertEquals(
            listOf(TrackMenuAction.PlayNext, TrackMenuAction.AudioQuality, TrackMenuAction.Tempo),
            actions.subList(playNext, playNext + 3),
        )
        val unknown = TrackMenuLogic.actions(full, canRemove = false, tempo = true)
        assertEquals(TrackMenuAction.Tempo, unknown[unknown.indexOf(TrackMenuAction.PlayNext) + 1])
        assertEquals(false, TrackMenuAction.AudioQuality in unknown)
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
            listOf(
                TrackMenuAction.Like,
                TrackMenuAction.AddToPlaylist,
                TrackMenuAction.AddToQueue,
                TrackMenuAction.PlayNext,
                TrackMenuAction.Download,
                TrackMenuAction.Share,
                TrackMenuAction.CopyLink,
            ),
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
        assertEquals(TrackMenuAction.FindVersions, actions[actions.indexOf(TrackMenuAction.Download) - 1])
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
    fun shareFallbackDropsQueryAndRejectsAudioFiles() {
        assertEquals("Артист — Трек\nhttps://soundcloud.com/a/t", TrackMenuLogic.shareText(full.copy(url = full.url + "?si=test")))
        assertNull(TrackMenuLogic.shareText(full.copy(url = "https://cdn.example.org/file?id=42")))
        assertNull(TrackMenuLogic.shareText(full.copy(url = "file:///music/audio")))
    }

    @Test
    fun shareTextNeedsLink() {
        assertEquals("Артист — Трек\nhttps://soundcloud.com/a/t", TrackMenuLogic.shareText(full))
        assertNull(TrackMenuLogic.shareText(full.copy(url = null)))
        assertNull(TrackMenuLogic.shareText(full.copy(url = "  ")))
    }

    @Test
    fun shareTextPrefersSonarLinkAndFallsBackToServiceLink() {
        assertEquals("Артист — Трек\nhttps://try-sonar.ru/t/aB3dE9z", TrackMenuLogic.shareText(full, "https://try-sonar.ru/t/aB3dE9z"))
        assertEquals("Артист — Трек\nhttps://soundcloud.com/a/t", TrackMenuLogic.shareText(full, null))
        assertNull(TrackMenuLogic.shareText(full.copy(url = null), null))
    }

    @Test
    fun localTrackWithServiceLinkCanOnlyShare() {
        val local = Track(ref = "local:1", title = "T", artist = "", url = "https://example.org/a")
        val actions = TrackMenuLogic.actions(local, canRemove = false)
        assertEquals(true, TrackMenuAction.Share in actions)
        assertEquals(false, TrackMenuAction.CopyLink in actions)
    }

    @Test
    fun localTrackWithoutLinkHasNoShareItems() {
        val actions = TrackMenuLogic.actions(Track(ref = "local:1", title = "T", artist = ""), canRemove = false)
        assertEquals(false, TrackMenuAction.Share in actions)
        assertEquals(false, TrackMenuAction.CopyLink in actions)
    }

    @Test
    fun copyToastTellsShortLongAndClipboardFailure() {
        assertEquals("Ссылка на трек скопирована", TrackMenuLogic.copyLinkToast(ShareLinkKind.Short, copied = true))
        // сервер не спрашивали (офлайн, не вошли) — это не неудача
        assertEquals("Ссылка на трек скопирована", TrackMenuLogic.copyLinkToast(ShareLinkKind.Long, copied = true))
        assertEquals(
            "Короткую ссылку получить не удалось — скопирована длинная",
            TrackMenuLogic.copyLinkToast(ShareLinkKind.LongAfterFailure, copied = true),
        )
        // буфер отказал — успеха не показываем, как бы ни получили ссылку
        for (kind in ShareLinkKind.entries) {
            assertEquals("Не удалось скопировать ссылку", TrackMenuLogic.copyLinkToast(kind, copied = false))
        }
    }

    @Test
    fun shareToastOnlyWhenShortLinkFailed() {
        assertEquals(
            "Короткую ссылку получить не удалось — отправляю длинную",
            TrackMenuLogic.shareFailureToast(ShareLinkKind.LongAfterFailure),
        )
        assertNull(TrackMenuLogic.shareFailureToast(ShareLinkKind.Short))
        assertNull(TrackMenuLogic.shareFailureToast(ShareLinkKind.Long))
        assertNull(TrackMenuLogic.shareFailureToast(null))
    }

    @Test
    fun lineWithoutArtistIsTitleOnly() {
        assertEquals("Трек", TrackMenuLogic.line(full.copy(artist = "")))
    }

    @Test
    fun coverAndSleepRowsOnlyWhenAsked() {
        val plain = TrackMenuLogic.actions(full, canRemove = false)
        assertEquals(false, TrackMenuAction.SaveCover in plain)
        assertEquals(false, TrackMenuAction.SleepTimer in plain)
        val both = TrackMenuLogic.actions(full, canRemove = true, coverAvailable = true, sleepTimer = true)
        val download = both.indexOf(TrackMenuAction.Download)
        assertEquals(download + 1, both.indexOf(TrackMenuAction.SaveCover))
        assertEquals(download + 2, both.indexOf(TrackMenuAction.SleepTimer))
        assertEquals(true, both.indexOf(TrackMenuAction.SleepTimer) < both.indexOf(TrackMenuAction.RemoveFromPlaylist))
    }

    @Test
    fun devicesRowOnlyForCurrentTrackBetweenCoverAndSleep() {
        val plain = TrackMenuLogic.actions(full, canRemove = false, coverAvailable = true, sleepTimer = true)
        assertEquals(false, TrackMenuAction.Devices in plain)
        val current = TrackMenuLogic.actions(full, canRemove = true, coverAvailable = true, sleepTimer = true, devices = true)
        assertEquals(current.indexOf(TrackMenuAction.SaveCover) + 1, current.indexOf(TrackMenuAction.Devices))
        assertEquals(current.indexOf(TrackMenuAction.Devices) + 1, current.indexOf(TrackMenuAction.SleepTimer))
    }

    @Test
    fun blendRowOnlyForCurrentTrackRightAfterDevices() {
        val plain = TrackMenuLogic.actions(full, canRemove = false, coverAvailable = true, sleepTimer = true, devices = true)
        assertEquals(false, TrackMenuAction.Blend in plain)
        val current = TrackMenuLogic.actions(
            full, canRemove = true, coverAvailable = true, sleepTimer = true, devices = true, blend = true,
        )
        assertEquals(current.indexOf(TrackMenuAction.Devices) + 1, current.indexOf(TrackMenuAction.Blend))
        assertEquals(current.indexOf(TrackMenuAction.Blend) + 1, current.indexOf(TrackMenuAction.SleepTimer))
    }
}
