package com.folzy.sonar.core.rooms

import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Синхронизация комнат — те же случаи, что iPhone `RoomCoreTests` (testClockOffset…, testSyncActions)
// и ПК `windows/src/lib/rooms/room-sync.test.ts`.
class RoomSyncTest {
    @Test
    fun clockOffsetPicksMinRttAndMiddleOfPath() {
        // настоящие часы сервера = наши + 5000; второй пинг почти без задержки
        val est = RoomSync.clockOffset(
            listOf(
                ClockSample(sent = 0, server = 5300, received = 400),
                ClockSample(sent = 1000, server = 6020, received = 1040),
                ClockSample(sent = 2000, server = 7150, received = 2200),
            ),
        )
        assertEquals(ClockEstimate(offset = 5000, rtt = 40), est)
        assertEquals(15_000L, RoomSync.serverTime(localNow = 10_000, clock = est))
    }

    @Test
    fun brokenPingsAndEmptyGiveNull() {
        assertNull(RoomSync.clockOffset(emptyList()))
        assertNull(RoomSync.clockOffset(listOf(ClockSample(sent = 10, server = 0, received = 5))))
        assertEquals(100L, RoomSync.serverTime(localNow = 100, clock = null))
    }

    @Test
    fun asymmetricPathErrorIsAtMostHalfRtt() {
        // туда 90 мс, обратно 10: сервер ответил в наши 90 → его часы 90 + 1000
        val est = RoomSync.clockOffset(listOf(ClockSample(sent = 0, server = 1090, received = 100)))!!
        assertTrue(abs(est.offset - 1000L) <= est.rtt / 2.0)
    }

    @Test
    fun negativeHalfRoundsAwayFromZeroLikeSwift() {
        // смещение −2.5 мс: iPhone `.rounded()` даёт −3, а `roundToLong()` — −2
        assertEquals(-3L, RoomSync.clockOffset(listOf(ClockSample(sent = 0, server = 0, received = 5)))?.offset)
    }

    private fun playing(position: Long, at: Long = 0) = RoomAnchor(serverTs = at, position = position)

    @Test
    fun underThresholdDoesNothing() {
        assertEquals(
            SyncAction.None(drift = -100L),
            RoomSync.action(playing = true, anchor = playing(0), localPosition = 10_100, serverNow = 10_000),
        )
    }

    @Test
    fun behindNudgesFasterAheadNudgesSlower() {
        assertEquals(
            SyncAction.Nudge(rate = 1 + RoomSync.RATE, drift = 1000L),
            RoomSync.action(playing = true, anchor = playing(0), localPosition = 9000, serverNow = 10_000),
        )
        assertEquals(
            SyncAction.Nudge(rate = 1 - RoomSync.RATE, drift = -1000L),
            RoomSync.action(playing = true, anchor = playing(0), localPosition = 11_000, serverNow = 10_000),
        )
        // секунду при 3 % догоняем примерно за 33 с — поэтому больше 2 с уже перематываем
        assertEquals(33_333L, RoomSync.nudgeDuration(1000))
    }

    @Test
    fun overTwoSecondsSeeksToLeaderPosition() {
        assertEquals(
            SyncAction.Seek(position = 15_000L, drift = 14_000L),
            RoomSync.action(playing = true, anchor = playing(5000), localPosition = 1000, serverNow = 10_000),
        )
    }

    @Test
    fun pausedSeeksStraightToPointWithoutNudge() {
        val paused = playing(30_000)
        assertEquals(
            SyncAction.Seek(position = 30_000L, drift = 1000L),
            RoomSync.action(playing = false, anchor = paused, localPosition = 29_000, serverNow = 99_000),
        )
        assertTrue(
            RoomSync.action(playing = false, anchor = paused, localPosition = 30_100, serverNow = 99_000) is SyncAction.None,
        )
    }

    @Test
    fun trackNotStartedYetWaits() {
        assertEquals(
            SyncAction.Wait(startIn = 1500L),
            RoomSync.action(playing = true, anchor = playing(0, at = 11_500), localPosition = 0, serverNow = 10_000),
        )
    }
}
