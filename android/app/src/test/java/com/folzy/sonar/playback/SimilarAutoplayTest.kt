package com.folzy.sonar.playback

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.share.SettingsFileV2
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.Test

class SimilarAutoplayTest {
    private fun song(id: Int) = Track("sc:$id", "Track $id", "Artist", listOf(ArtistRef("sca:1", "Artist")), durationMs = 120000)
    private fun queue() = QueueModel(listOf(song(0), song(1)), listOf(0, 1), 0)

    @Test fun excludesBansDuplicatesAndPreservesVersions() {
        val copy = song(0).copy(ref = "ym:300", artists = listOf(ArtistRef("yma:2", "Artist")), durationMs = 123000)
        val repost = song(4).copy(title = "Artist — Track 0")
        val remix = song(0).copy(ref = "sc:5", title = "Track 0 (remix)")
        val fresh = SimilarAutoplay.fresh(queue().items, listOf(
            listOf(song(0), copy, repost, song(3), remix, song(6)),
            listOf(song(2).copy(available = false), song(7), song(8), song(3)) + (9..30).map(::song)
        )) { it.ref == "sc:8" }
        assertEquals(10, fresh.size)
        assertEquals(listOf(song(7), song(3), remix, song(9), song(6)), fresh.take(5))
    }

    @Test fun trimPreservesManualCopiesPinnedHistoryAndOtherSourcesOnRestore() {
        val q = SimilarAutoplay.append(queue(), listOf(song(2), song(3), song(4))).enqueue(song(4), false)
        val marked = q.copy(origins = q.origins.copy(pinned = setOf(3)), pos = 2)
        val snapshot = PlaybackSnapshot.build("u", 0, 0, q.items, q.order, 2, 0, false, RepeatMode.Off, null,
            origins = marked.origins)!!
        val origins = PlaybackSnapshot.parse(PlaybackSnapshot.encode(snapshot), "u")!!.origins
        assertEquals(marked.origins, origins)
        val trimmed = SimilarAutoplay.trim(marked.copy(origins = origins), false)
        assertEquals(listOf(0, 1, 2, 3, 4).map(::song), trimmed.ordered)
        assertEquals(setOf(4), trimmed.origins.manual)
        assertEquals(setOf(3), trimmed.origins.pinned)
        assertEquals(2, trimmed.pos)
        assertEquals(listOf(song(1), song(2), song(4)), SimilarAutoplay.trim(q.copy(pos = 1), true).ordered.drop(1))
        val wave = queue().appended(listOf(song(2), song(3)))
        assertSame(wave, SimilarAutoplay.trim(wave, false))
    }

    @Test fun onlyOrdinaryOnlinePlaybackCanExtendTheQueue() {
        fun can(repeat: RepeatMode = RepeatMode.Off, offline: Boolean = false, personal: Boolean = true,
                wave: Boolean = false, special: Boolean = false, restricted: Boolean = false) =
            SimilarAutoplay.allowed(repeat, offline, personal, wave, special, restricted)
        assertTrue(can())
        assertFalse(can(RepeatMode.One))
        assertFalse(can(RepeatMode.All))
        assertFalse(can(offline = true))
        assertFalse(can(personal = false))
        assertFalse(can(wave = true))
        assertFalse(can(special = true))
        assertFalse(can(restricted = true))
    }

    @Test fun artistBanOnlyDropsRecommendationsNotTheOriginalOrManualCopy() {
        val queue = SimilarAutoplay.append(queue(), listOf(song(3), song(4))).enqueue(song(4), false)
        assertEquals(listOf(song(0), song(1), song(4)), SimilarAutoplay.dropArtists(queue, setOf("artist"), false).ordered)
    }

    @Test fun queueUndoKeepsNewSuggestions() {
        val before = queue()
        val edit = QueueBatch(1, 1, setOf(1)).apply(before, false)!!
        val after = edit.withTail { SimilarAutoplay.append(it, listOf(song(4))) }
        val undone = after.undo(after.after, false) { true }!!
        assertEquals(listOf(song(0), song(1), song(4)), undone.ordered)
        assertEquals(before, SimilarAutoplay.trim(undone, false))
    }

    @Test fun staleResponsesDoNotModifyANewSessionAndErrorsAreThrottled() = runBlocking {
        var valid = true
        val first = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var calls = 0
        val driver = SimilarQueueDriver(this, {
            calls++
            first.complete(Unit)
            resume.await()
            if (calls > 1) throw java.io.IOException()
            listOf(song(2))
        }, { { false } })
        fun request(now: Long) = driver.request(queue(), 1, now, 90000, { valid }) { fail("stale response") }
        request(0)
        first.await()
        valid = false
        resume.complete(Unit)
        yield()
        valid = true
        request(14999)
        yield()
        assertEquals(1, calls)
        request(15000)
        yield()
        assertEquals(3, calls)
        driver.cancel()
    }

    @Test fun networkRetriesWaitForLastTrackAndFinalMinute() = runBlocking {
        var calls = 0
        val driver = SimilarQueueDriver(this, { calls++; throw java.io.IOException() }, { { false } })
        suspend fun request(pos: Int, time: Long, remaining: Long) {
            driver.request(queue().copy(pos = pos), 1, time, remaining, { true }) { fail() }
            yield()
        }
        request(0, 0, 120000)
        request(0, 15000, 50000)
        assertEquals(2, calls)
        request(1, 30000, 120000)
        request(1, 45000, 60001)
        assertEquals(4, calls)
        request(1, 60000, 60000)
        request(1, 74999, 40000)
        assertEquals(6, calls)
    }

    @Test fun providerResultIsAppliedOnlyNearEndAfterFiltering() = runBlocking {
        val appended = CompletableDeferred<List<Track>>()
        var calls = 0
        val driver = SimilarQueueDriver(this, { calls++; listOf(song(2), song(3)) }, { { it.ref == "sc:2" } })
        val queue = queue().append(listOf(song(5), song(6)))
        driver.request(queue, 1, 0, 90000, { true }) { fail() }
        yield()
        assertEquals(0, calls)
        driver.request(queue.copy(pos = 1), 1, 0, 90000, { true }) { appended.complete(it) }
        assertEquals(listOf(song(3)), withTimeout(5000) { appended.await() })
        assertEquals(2, calls)
        assertEquals(true, SettingsFileV2.defaults[SimilarAutoplay.KEY])
        val values = mapOf(SimilarAutoplay.KEY to false)
        assertEquals(values, SettingsFileV2.decode(SettingsFileV2.encode(values)))
    }
}
