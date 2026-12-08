package com.folzy.sonar.ui.components

import com.folzy.sonar.core.downloads.DownloadState
import kotlin.test.assertEquals
import org.junit.Test

/** Значок «скачан», кольцо прогресса и приглушение строки трека. */
class TrackRowBadgeTest {
    @Test
    fun nothingForFreshTrack() {
        assertEquals(TrackBadge.None, TrackRowBadge.badge(isDownloaded = false, state = null))
    }

    @Test
    fun checkMarkForDownloadedTrack() {
        assertEquals(TrackBadge.Done, TrackRowBadge.badge(isDownloaded = true, state = null))
    }

    @Test
    fun ringForQueuedAndDownloading() {
        assertEquals(TrackBadge.Ring(0f), TrackRowBadge.badge(false, DownloadState.Queued))
        assertEquals(TrackBadge.Ring(0.5f), TrackRowBadge.badge(false, DownloadState.Downloading(0.5)))
        assertEquals(TrackBadge.Ring(1f), TrackRowBadge.badge(false, DownloadState.Downloading(3.0)))
    }

    @Test
    fun failedDownloadShowsNothing() {
        assertEquals(TrackBadge.None, TrackRowBadge.badge(false, DownloadState.Failed("нет сети")))
    }

    @Test
    fun redownloadingKeepsRingOverDoneMark() {
        assertEquals(TrackBadge.Ring(0.2f), TrackRowBadge.badge(true, DownloadState.Downloading(0.2)))
    }

    @Test
    fun rowIsDimmedWhenUnavailableOrMissingOffline() {
        assertEquals(1f, TrackRowBadge.alpha(available = true, offline = false, playsOffline = false))
        assertEquals(1f, TrackRowBadge.alpha(available = true, offline = true, playsOffline = true))
        assertEquals(TrackRowBadge.UNAVAILABLE_ALPHA, TrackRowBadge.alpha(available = false, offline = false, playsOffline = true))
        assertEquals(TrackRowBadge.UNAVAILABLE_ALPHA, TrackRowBadge.alpha(available = true, offline = true, playsOffline = false))
    }
}
