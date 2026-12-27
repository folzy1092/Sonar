package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineQueue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Очередь при включении офлайна: что уходит из «Далее» и «Было», когда гасить текущий (`OfflinePrunePlan`). */
class OfflinePlaybackTest {
    @Test fun changingEntryOrGoingOnlineDuringAnyFadeStepCannotPauseTheNewSource() = kotlinx.coroutines.runBlocking {
        for (cancelAt in 0..OfflineQueue.FADE_STEPS + 1) {
            var step = 0
            var pauses = 0
            val volumes = mutableListOf<Float>()
            fadeWhileCurrent(.7f, { step < cancelAt }, { volumes.add(it) }, { pauses++ }, { step++ })
            assertEquals(minOf(cancelAt, OfflineQueue.FADE_STEPS), volumes.size)
            assertEquals(if (cancelAt > OfflineQueue.FADE_STEPS) 1 else 0, pauses)
            assertTrue(volumes.zipWithNext().all { (a,b) -> b < a })
        }
    }

    private val tracks = listOf("a", "b", "c", "d", "e").map { Track(ref = "sc:$it", title = it, artist = "x", durationMs = 1000) }
    private fun local(vararg names: String): (String) -> Boolean = { ref -> ref in names.map { "sc:$it" } }

    @Test
    fun dropsUnavailableBeforeAndAfterAndKeepsCurrentPosition() {
        val result = OfflinePrunePlan.plan(tracks, listOf(0, 1, 2, 3, 4), pos = 2, isPlaying = true, isLocal = local("a", "c", "e"))

        assertEquals(listOf(0, 2, 4), result.order)
        assertEquals(1, result.pos)
        assertFalse(result.fadeCurrent)
    }

    @Test
    fun unavailableCurrentStaysInQueueAndFadesWhenPlaying() {
        val result = OfflinePrunePlan.plan(tracks, listOf(0, 1, 2, 3, 4), pos = 1, isPlaying = true, isLocal = local("a", "d"))

        assertEquals(listOf(0, 1, 3), result.order)
        assertEquals(1, result.pos)
        assertTrue(result.fadeCurrent)
    }

    @Test
    fun unavailableCurrentOnPauseDoesNotFade() {
        val result = OfflinePrunePlan.plan(tracks, listOf(0, 1, 2), pos = 1, isPlaying = false, isLocal = local("a"))

        assertEquals(listOf(0, 1), result.order)
        assertFalse(result.fadeCurrent)
    }

    @Test
    fun respectsShuffledOrder() {
        val result = OfflinePrunePlan.plan(tracks, listOf(3, 0, 4, 2, 1), pos = 2, isPlaying = true, isLocal = local("d", "e", "b"))

        assertEquals(listOf(3, 4, 1), result.order)
        assertEquals(1, result.pos)
        assertFalse(result.fadeCurrent)
    }

    @Test
    fun emptyQueueStaysEmpty() {
        val result = OfflinePrunePlan.plan(tracks, emptyList(), pos = 0, isPlaying = false, isLocal = local())

        assertEquals(emptyList(), result.order)
        assertFalse(result.fadeCurrent)
    }

    @Test
    fun fadeGoesDownInEqualStepsToSilence() {
        val volumes = OfflinePrunePlan.fadeVolumes(1f)

        assertEquals(OfflineQueue.FADE_STEPS, volumes.size)
        assertEquals(0f, volumes.last())
        assertEquals(volumes.sortedDescending(), volumes)
        assertTrue(volumes.first() < 1f)
        val expectedFirst = 0.5f * (OfflineQueue.FADE_STEPS - 1) / OfflineQueue.FADE_STEPS
        assertEquals(expectedFirst, OfflinePrunePlan.fadeVolumes(0.5f).first(), 1e-5f)
    }

    @Test
    fun offlineTurnedOnDuringResolvePausesInsteadOfSkipping() {
        assertTrue(OfflineFailurePlan.pausesInstead(offlineAtStart = false, offlineNow = true))
    }

    @Test
    fun failureWithOfflineAlreadyOnIsAnOrdinaryError() {
        assertFalse(OfflineFailurePlan.pausesInstead(offlineAtStart = true, offlineNow = true))
    }

    @Test
    fun failureOnlineSkipsAsBefore() {
        assertFalse(OfflineFailurePlan.pausesInstead(offlineAtStart = false, offlineNow = false))
        assertFalse(OfflineFailurePlan.pausesInstead(offlineAtStart = true, offlineNow = false))
    }

    @Test
    fun exoErrorOnLocalFileIsAnOrdinaryTrackError() {
        // файл с телефона не открылся: не сеть оборвана — обычная ошибка, пропуск как раньше
        assertFalse(OfflineFailurePlan.pausesOnPlayerError(offlineNow = true, trackIsLocal = true))
    }

    @Test
    fun exoErrorOnNetworkTrackWithOfflineOnPausesInsteadOfSkipping() {
        // офлайн включили посреди трека, что подгрузился из сети (в том числе бесшовным переходом): встаём на нём
        assertTrue(OfflineFailurePlan.pausesOnPlayerError(offlineNow = true, trackIsLocal = false))
    }

    @Test
    fun exoErrorWithOfflineOffIsAnOrdinaryError() {
        assertFalse(OfflineFailurePlan.pausesOnPlayerError(offlineNow = false, trackIsLocal = false))
        assertFalse(OfflineFailurePlan.pausesOnPlayerError(offlineNow = false, trackIsLocal = true))
    }
}
