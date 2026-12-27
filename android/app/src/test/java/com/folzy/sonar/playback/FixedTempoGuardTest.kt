package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

// «В темпе трека»: когда подбор отменяется и что говорит человеку. Сверено с ПК (`fixed-tempo-wave.svelte.ts`).
class FixedTempoGuardTest {
    private fun track(n: Int) = Track(ref = "sc:$n", title = "T$n", artist = "A$n")

    private fun state(vararg tracks: Track, playing: Boolean = true, context: String? = "Любимые") =
        PlaybackState(current = tracks.first(), isPlaying = playing, queue = tracks.toList(), context = context)

    private fun snap(
        state: PlaybackState,
        account: String = "u1",
        forwarding: Boolean = false,
        rate: Double = 1.0,
        queueRevision: Long = 7L,
    ) = FixedTempoSnapshot.of(state, account, forwarding, rate, queueRevision)

    private fun verdict(initial: FixedTempoSnapshot, now: FixedTempoSnapshot, active: Boolean = true, offline: Boolean = false) =
        FixedTempoGuard.check(initial, now, active, offline)

    @Test
    fun `autoplay appending to the queue does not cancel`() {
        val before = snap(state(track(1), track(2)))
        val after = snap(state(track(1), track(2), track(3), track(4)))
        assertEquals(FixedTempoVerdict.Ok, verdict(before, after))
    }

    @Test
    fun `pause does not cancel`() {
        val before = snap(state(track(1), playing = true))
        val after = snap(state(track(1), playing = false))
        assertEquals(FixedTempoVerdict.Ok, verdict(before, after))
    }

    @Test
    fun `pause, seek, shuffle and automatic queue changes do not cancel`() {
        val before = snap(state(track(1), track(2), track(3)))
        val after = snap(
            state(track(1), track(3), track(2), playing = false).copy(positionMs = 42_000, shuffle = true, repeat = RepeatMode.All),
        )
        assertEquals(FixedTempoVerdict.Ok, verdict(before, after))
    }

    @Test
    fun `another current track cancels with the changed text`() {
        val verdict = verdict(snap(state(track(1), track(2))), snap(state(track(2), track(1))))
        assertEquals(FixedTempoVerdict.Changed, verdict)
        assertEquals("Подбор по темпу отменён: сменился трек", FixedTempoGuard.message(verdict))
    }

    @Test
    fun `another context, account, forwarding or room cancels with the changed text`() {
        val before = snap(state(track(1)))
        listOf(
            snap(state(track(1), context = "Поиск")),
            snap(state(track(1)), account = "u2"),
            snap(state(track(1)), forwarding = true),
            snap(state(track(1), context = "room:42")),
        ).forEach { assertEquals(FixedTempoVerdict.Changed, verdict(before, it)) }
    }

    @Test
    fun `offline gives the network text`() {
        val s = snap(state(track(1)))
        val verdict = verdict(s, s, offline = true)
        assertEquals(FixedTempoVerdict.Offline, verdict)
        assertEquals("Нет сети для подбора по темпу", FixedTempoGuard.message(verdict))
    }

    @Test
    fun `cancelled coroutine is silent even when the track changed`() {
        val verdict = verdict(snap(state(track(1))), snap(state(track(2))), active = false)
        assertEquals(FixedTempoVerdict.Cancelled, verdict)
        assertNull(FixedTempoGuard.message(verdict))
    }

    @Test
    fun `manual edit cannot be overwritten even with the same current track and context`() {
        val playing = state(track(1), track(2))
        val verdict = verdict(snap(playing), snap(playing, queueRevision = 8))
        assertEquals(FixedTempoVerdict.QueueEdited, verdict)
        assertEquals("Сейчас режим не включился. Попробуй ещё раз.", FixedTempoGuard.message(verdict))
    }

    @Test
    fun staleDuplicateSessionOrLanguageOptionsRejectTheResult() {
        val before = snap(state(track(1), track(1)))
        assertEquals(FixedTempoVerdict.Changed, verdict(before, before.copy(timeline = 9)))
        assertEquals(FixedTempoVerdict.Changed, verdict(before, before.copy(accountGeneration = 3)))
        assertEquals(FixedTempoVerdict.Changed, verdict(before, before.copy(seedRef = "sc:2")))
        val empty = before.copy(currentRef = null, context = null, seedRef = "sc:9")
        assertEquals(FixedTempoVerdict.Ok, verdict(empty, empty.copy(timeline = 99)))
        assertEquals(FixedTempoVerdict.QueueEdited, verdict(before, before.copy(options = 2)))
    }

    @Test
    fun `manual rate change is reported as not started`() {
        val verdict = verdict(snap(state(track(1))), snap(state(track(1)), rate = 1.05))
        assertEquals(FixedTempoVerdict.Unsafe, verdict)
        assertEquals("Сейчас режим не включился. Попробуй ещё раз.", FixedTempoGuard.message(verdict))
    }
}
