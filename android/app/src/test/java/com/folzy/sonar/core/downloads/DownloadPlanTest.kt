package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** «Скачать» (`docs/OFFLINE.md` §8): оценка пачки, подбор под лимит, HLS, автоскачивание Любимых — порт `DownloadPlanTests.swift`. */
class DownloadPlanTest {
    private fun track(ref: String, ms: Int = 1000) = Track(ref = ref, title = ref, artist = "a", durationMs = ms)

    @Test
    fun trackBytesByServiceAndQuality() {
        // Яндекс high — 320 кбит/с, остальные — 160; секунда = кбит/с × 1000 / 8
        assertEquals(40_000, DownloadPlan.trackBytes(track("ym:1"), "high"))
        assertEquals(20_000, DownloadPlan.trackBytes(track("sc:1"), "high"))
        assertEquals(125_000, DownloadPlan.trackBytes(track("ym:1"), "что-то"), "неизвестное — как FLAC")
        assertEquals(210_000L * 160 / 8, DownloadPlan.trackBytes(track("sc:1", ms = 0), "high"), "без длительности — средняя песня")
        assertEquals(60_000, DownloadPlan.batchBytes(listOf(track("ym:1"), track("sc:1")), "high"))
    }

    @Test
    fun needsConfirmThresholds() {
        assertFalse(DownloadPlan.needsConfirm(50, 1L shl 30))
        assertTrue(DownloadPlan.needsConfirm(51, 0))
        assertTrue(DownloadPlan.needsConfirm(1, (1L shl 30) + 1))
    }

    @Test
    fun batchFitsFreeSpace() {
        val tracks = listOf(track("sc:1"), track("sc:2"))
        assertTrue(DownloadPlan.Batch(tracks, "high", free = null).fits, "место не узнали — пробуем")
        assertTrue(DownloadPlan.Batch(tracks, "high", free = 1L shl 20).fits)
        assertFalse(DownloadPlan.Batch(tracks, "high", free = 30_000).fits)
        assertFalse(DownloadPlan.Batch(tracks, "high", free = null).needsConfirm)
    }

    @Test
    fun batchSummaryNamesCountSizeAndFree() {
        val summary = DownloadPlan.Batch(listOf(track("sc:1")), "high", free = 5L shl 30).summary
        assertTrue(summary.contains("1 трек") && summary.contains("5.0"), summary)
    }

    @Test
    fun bytesTextPicksUnit() {
        assertEquals("340 МБ", DownloadPlan.bytesText(340L shl 20))
        assertEquals("1.5 ГБ", DownloadPlan.bytesText((1L shl 30) + (1L shl 29)))
        assertEquals("1 МБ", DownloadPlan.bytesText(10), "меньше мегабайта — всё равно 1 МБ")
    }

    @Test
    fun fitToLimitStopsAtFirstMisfit() {
        val small = (1..3).map { track("sc:$it") } // по 20 000
        assertEquals(listOf("sc:1", "sc:2"), DownloadPlan.fitToLimit(small, used = 0, limit = 50_000, quality = "high").map { it.ref })
        assertEquals(emptyList(), DownloadPlan.fitToLimit(small, used = 40_000, limit = 50_000, quality = "high"))
        // большой свежий лайк не влез — мелкие старые за ним не обгоняют
        val order = listOf(track("sc:big", ms = 10_000), track("sc:old"))
        assertEquals(emptyList(), DownloadPlan.fitToLimit(order, used = 0, limit = 100_000, quality = "high"))
    }

    @Test
    fun freeBytesLooksAtNearestExistingParent() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "no-such-${System.nanoTime()}/deep")
        assertTrue((DownloadPlan.freeBytes(dir) ?: 1) > 0)
    }

    // MARK: HLS

    @Test
    fun hlsMp3Segments() {
        val base = "https://cf.sndcdn.com/a/playlist.m3u8"
        val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\n0.mp3\n#EXTINF:10,\nhttps://x.com/1.mp3\n#EXT-X-ENDLIST\n"
        assertEquals(
            HLSPlaylist.Mp3(listOf("https://cf.sndcdn.com/a/0.mp3", "https://x.com/1.mp3")),
            HLSPlaylist.parse(text, base),
        )
    }

    @Test
    fun hlsFragmentedMp4() {
        val base = "https://cf.sndcdn.com/a/p.m3u8"
        val text = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:6,\nseg1.m4s\n"
        assertEquals(
            HLSPlaylist.Fmp4("https://cf.sndcdn.com/a/init.mp4", listOf("https://cf.sndcdn.com/a/seg1.m4s")),
            HLSPlaylist.parse(text, base),
        )
    }

    @Test
    fun hlsVariantAndRejects() {
        val base = "https://cf.sndcdn.com/a/master.m3u8"
        assertEquals(
            HLSPlaylist.Variant("https://cf.sndcdn.com/a/low/index.m3u8"),
            HLSPlaylist.parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=128000\nlow/index.m3u8\n", base),
        )
        assertNull(HLSPlaylist.parse("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:10,\n0.mp3\n", base), "шифрованное")
        assertNull(HLSPlaylist.parse("#EXTM3U\n#EXTINF:10,\n0.ts\n", base), "MPEG-TS")
        assertNull(HLSPlaylist.parse("<html>", base), "не плейлист")
        assertNull(HLSPlaylist.parse("#EXTM3U\n#EXT-X-ENDLIST\n", base), "без кусков")
    }

    // MARK: обложка и имена

    @Test
    fun coverNameIgnoresSize() {
        val big = DownloadStore.coverName("https://i1.sndcdn.com/artworks-a-t500x500.jpg")
        assertEquals(big, DownloadStore.coverName("https://i1.sndcdn.com/artworks-a-large.jpg?x=1"))
        assertNotEquals(big, DownloadStore.coverName("https://i1.sndcdn.com/artworks-b-t500x500.jpg"))
        assertTrue(big.endsWith(".jpg"))
    }

    @Test
    fun fileNameKeepsOnlySafeCharacters() {
        assertEquals("sc_123.mp3", DownloadStore.fileName("sc:123", "mp3"))
        assertEquals("ym_1_2-x.flac", DownloadStore.fileName("ym:1:2-x", "flac"))
        assertEquals("sc__.part", DownloadStore.fileName("sc/é", "part"))
    }

    @Test
    fun sniffExtensionByHeader() {
        assertEquals("flac", DownloadStore.sniffExtension("fLaC....".toByteArray()))
        assertEquals("m4a", DownloadStore.sniffExtension(byteArrayOf(0, 0, 0, 0x20) + "ftypM4A ".toByteArray()))
        assertEquals("mp3", DownloadStore.sniffExtension("ID3\u0004".toByteArray()))
        assertEquals("mp3", DownloadStore.sniffExtension(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte())))
        assertNull(DownloadStore.sniffExtension("<html>".toByteArray()), "страница ошибки")
        assertNull(DownloadStore.sniffExtension(ByteArray(0)))
    }

    @Test
    fun fileExtensionByQualityAndMime() {
        assertEquals("flac", DownloadSource.fileExtension("FLAC · Яндекс"))
        assertEquals("m4a", DownloadSource.fileExtension("AAC 256"))
        assertEquals("mp3", DownloadSource.fileExtension("MP3 320"))
        assertEquals("flac", DownloadStore.fileExtension("audio/flac"))
        assertEquals("m4a", DownloadStore.fileExtension("audio/mp4"))
        assertEquals("mp3", DownloadStore.fileExtension("audio/mpeg"))
    }

    // MARK: автоскачивание Любимых

    @Test
    fun likedPlanSkipsHaveAndCountsQueued() {
        // час FLAC ≈ 450 МБ; скачан a, в очереди b — новые c, d влезают в 2 ГБ, e уже нет
        val liked = listOf("ym:a", "ym:b", "ym:c", "ym:d", "ym:e").map { track(it, ms = 3_600_000) }
        val one = DownloadPlan.trackBytes(liked[0], "lossless")
        val plan = LikedAutoDownload.plan(
            liked = liked,
            isDownloaded = { it == "ym:a" },
            isQueued = { it == "ym:b" },
            downloadedBytes = one,
            limitGB = 2,
            quality = "lossless",
        )
        assertEquals(listOf("ym:c", "ym:d"), plan.map { it.ref })

        val full = LikedAutoDownload.plan(liked, { false }, { false }, downloadedBytes = 2L shl 30, limitGB = 2, quality = "lossless")
        assertEquals(emptyList(), full, "лимит уже занят")
    }

    @Test
    fun likedPlanSkipsFailedAndNotDownloadable() {
        val liked = listOf("ym:a", "ym:b", "yt:c", "sp:d", "local:e", "sc:f").map { track(it, ms = 60_000) }
        val plan = LikedAutoDownload.plan(
            liked = liked,
            isDownloaded = { false },
            isQueued = { false },
            downloadedBytes = 0,
            limitGB = 5,
            quality = "lossless",
            isFailed = { it == "ym:b" },
        )
        assertEquals(listOf("ym:a", "sc:f"), plan.map { it.ref })
        assertFalse(LikedAutoDownload.canDownload("yt:1"))
        assertFalse(LikedAutoDownload.canDownload("sp:1"))
        assertFalse(LikedAutoDownload.canDownload("local:1"))
        assertTrue(LikedAutoDownload.canDownload("sc:1"))
        assertTrue(LikedAutoDownload.canDownload("ym:1"))
    }

    @Test
    fun networkStateUnmeteredNeedsInternet() {
        assertEquals(NetworkState(isOnline = true, isUnmetered = true), NetworkState.of(hasInternet = true, notMetered = true))
        assertEquals(NetworkState(isOnline = true, isUnmetered = false), NetworkState.of(hasInternet = true, notMetered = false))
        assertEquals(NetworkState(isOnline = false, isUnmetered = false), NetworkState.of(hasInternet = false, notMetered = true))
    }

    @Test
    fun downloadsWaitForConnectionEvenWhenMobileIsAllowed() {
        val none = NetworkState.of(hasInternet = false, notMetered = false)
        val mobile = NetworkState.of(hasInternet = true, notMetered = false)
        val wifi = NetworkState.of(hasInternet = true, notMetered = true)
        assertFalse(none.allowsDownloads(wifiOnly = false))
        assertFalse(none.allowsDownloads(wifiOnly = true))
        assertTrue(mobile.allowsDownloads(wifiOnly = false))
        assertFalse(mobile.allowsDownloads(wifiOnly = true))
        assertTrue(wifi.allowsDownloads(wifiOnly = true))
    }
}
