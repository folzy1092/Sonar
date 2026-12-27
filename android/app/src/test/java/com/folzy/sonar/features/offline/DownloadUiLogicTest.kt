package com.folzy.sonar.features.offline

import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Строка «Скачать» в меню трека, «Скачать всё» и подтверждения удаления — порт `downloadRow`, `downloadAll` iOS. */
class DownloadUiLogicTest {
    private fun track(ref: String, ms: Int = 1000) = Track(ref = ref, title = "T-$ref", artist = "A", durationMs = ms)

    @Test
    fun rowIsHiddenForLocalFiles() {
        assertEquals(DownloadRow.Hidden, DownloadMenuLogic.row(track("local:1"), isDownloaded = false, state = null))
    }

    @Test
    fun rowOffersDownloadForFreshTrack() {
        assertEquals(DownloadRow.Download, DownloadMenuLogic.row(track("sc:1"), isDownloaded = false, state = null))
    }

    @Test
    fun rowDistinguishesProgressAndQueue() {
        assertEquals(DownloadRow.Downloading(42), DownloadMenuLogic.row(track("sc:1"), false, DownloadState.Downloading(0.426)))
        assertEquals(DownloadRow.Queued, DownloadMenuLogic.row(track("sc:1"), false, DownloadState.Queued))
        assertEquals(DownloadRow.Downloading(100), DownloadMenuLogic.row(track("sc:1"), false, DownloadState.Downloading(1.7)))
        assertEquals("42 %", DownloadMenuLogic.percentText(42))
    }

    @Test
    fun rowOffersRemovalForDownloadedTrack() {
        assertEquals(DownloadRow.Remove, DownloadMenuLogic.row(track("sc:1"), isDownloaded = true, state = null))
    }

    @Test
    fun failedDownloadCanBeRetried() {
        assertEquals(DownloadRow.Retry("нет сети"), DownloadMenuLogic.row(track("sc:1"), false, DownloadState.Failed("нет сети")))
    }

    @Test
    fun startedToastNamesTheTrack() {
        assertEquals("Скачиваю «T-sc:1»", DownloadMenuLogic.startedToast(track("sc:1")))
    }

    @Test
    fun summaryCountsDistinctFilesAndRetriesOnlyFailures() {
        val tracks = listOf("sc:1", "sc:2", "sc:3", "sc:4", "sc:2", "local:10").map { track(it) }
        val states = mapOf("sc:2" to DownloadState.Failed("HTTP 400"), "sc:3" to DownloadState.Queued,
            "sc:4" to DownloadState.Downloading(0.7))
        val summary = DownloadAllLogic.summary(tracks, setOf("sc:1"), states)
        assertEquals(DownloadSummary(4, 1, 1, 1, listOf(tracks[1])), summary)
        assertTrue("Wi-Fi" in summary.text(wifi = true, offline = false))
        assertTrue("Wi-Fi" !in summary.text(wifi = true, offline = true))
        assertEquals(4, assertIs<DownloadAllPlan.Start>(plan(tracks)).tracks.size)
    }

    private fun plan(tracks: List<Track>, downloaded: Set<String> = emptySet(), queued: Set<String> = emptySet(), free: Long? = null) =
        DownloadAllLogic.plan(tracks, { it in downloaded }, { it in queued }, quality = "high", free = free)

    @Test
    fun queueIsNotAllDone() {
        val list = listOf(track("sc:1"), track("sc:2"))
        assertEquals(DownloadAllPlan.Queued, plan(list, downloaded = setOf("sc:1"), queued = setOf("sc:2")))
        assertEquals(DownloadAllPlan.AllDone, plan(list, downloaded = setOf("sc:1","sc:2")))
        assertEquals("Уже скачано", DownloadAllLogic.toast(DownloadAllPlan.AllDone))
    }

    @Test
    fun startsAtOnceWithOnlyMissingTracks() {
        val list = listOf(track("sc:1"), track("sc:2"), track("sc:3"))
        val result = plan(list, downloaded = setOf("sc:1"))
        assertIs<DownloadAllPlan.Start>(result)
        assertEquals(listOf("sc:2", "sc:3"), result.tracks.map { it.ref })
        assertNull(DownloadAllLogic.toast(result))
        assertEquals("Скачивание: 2 трека", DownloadAllLogic.startedToast(2))
    }

    @Test
    fun noSpaceNamesTheSummary() {
        val list = listOf(track("sc:1", ms = 600_000))
        val result = plan(list, free = 1000)
        assertIs<DownloadAllPlan.NoSpace>(result)
        assertTrue(DownloadAllLogic.toast(result)!!.startsWith("Не хватит места: 1 трек · ~"))
    }

    @Test
    fun asksBeforeALongBatch() {
        val list = (1..DownloadPlan.CONFIRM_TRACKS + 1).map { track("sc:$it") }
        val result = plan(list)
        assertIs<DownloadAllPlan.Confirm>(result)
        val message = DownloadAllLogic.confirmMessage(result.batch)
        assertTrue(message.startsWith("51 трек · ~"))
        assertTrue(message.endsWith("\nНе закрывай Sonar, пока качается"))
        assertNull(DownloadAllLogic.toast(result))
    }

    @Test
    fun clearMessageMentionsQueueOnlyWhenItIsNotEmpty() {
        val plain = DownloadClearLogic.clearMessage(12, 340L shl 20, hasQueue = false)
        assertEquals("Удалить 12 треков с телефона? Освободится 340 МБ.", plain)
        val withQueue = DownloadClearLogic.clearMessage(1, 2L shl 30, hasQueue = true)
        assertEquals("Удалить 1 трек с телефона? Освободится 2.0 ГБ. Загрузки в очереди тоже отменятся.", withQueue)
    }

    @Test
    fun likedSummaryShowsCountSizeAndLimit() {
        val batch = DownloadPlan.Batch(listOf(track("ym:1", ms = 8_000_000)), "high", free = null)
        val summary = DownloadClearLogic.likedSummary(batch, limitGB = 5)
        assertEquals("1 трек · ~" + DownloadPlan.bytesText(batch.bytes) + " · лимит 5.0 ГБ", summary)
        assertTrue(DownloadClearLogic.likedConfirmMessage(batch, 5).endsWith("\nНе закрывай Sonar, пока качается"))
    }

    @Test
    fun unwrapQuotesStripsQuotesAroundWholeTitle() {
        assertEquals("Название", DownloadMenuLogic.unwrapQuotes("«Название»"))
        assertEquals("Name", DownloadMenuLogic.unwrapQuotes("\"Name\""))
        assertEquals("Name", DownloadMenuLogic.unwrapQuotes("\u201EName\u201C"))
        assertEquals("Name", DownloadMenuLogic.unwrapQuotes("  \u201CName\u201D "))
    }

    @Test
    fun unwrapQuotesKeepsPartialQuotesAndPlainTitles() {
        assertEquals("\"Heroes\" (Remastered)", DownloadMenuLogic.unwrapQuotes("\"Heroes\" (Remastered)"))
        assertEquals("Say \"Hi\"", DownloadMenuLogic.unwrapQuotes("Say \"Hi\""))
        assertEquals("Плохой", DownloadMenuLogic.unwrapQuotes("Плохой"))
        assertEquals("\"", DownloadMenuLogic.unwrapQuotes("\""))
        assertEquals("\"\"", DownloadMenuLogic.unwrapQuotes("\"\""))
        assertEquals("\"Heroes\" / \"V-2 Schneider\"", DownloadMenuLogic.unwrapQuotes("\"Heroes\" / \"V-2 Schneider\""))
    }

    @Test
    fun startedToastHasOwnQuotesOnly() {
        val quoted = Track(ref = "sc:1", title = "«Название»", artist = "A", durationMs = 1000)
        assertEquals("Скачиваю «Название»", DownloadMenuLogic.startedToast(quoted))
    }
}
